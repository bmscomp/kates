package com.bmscomp.kates.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.reactive.messaging.memory.TestIncoming;
import io.smallrye.reactive.messaging.memory.TestingConnector;
import org.eclipse.microprofile.reactive.messaging.spi.Connector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.bmscomp.kates.domain.TestResult;
import com.bmscomp.kates.domain.events.TestEvent;

/**
 * Lifecycle events delivered through the {@code test-events-in} channel, the way
 * the Kafka consumer delivers them, reach a registered webhook.
 *
 * <p>{@code WebhookDeliveryIT} calls {@link WebhookService#onTestEvent} on the
 * test thread, where Quarkus keeps a request context active. The channel calls
 * it on a messaging worker thread, which has none, and that is the thread the
 * webhook path runs on in production. There the registration lookup threw
 * {@code ContextNotActiveException} for every DONE or FAILED event; on Kafka the
 * nack that follows stops the channel. The in-memory connector dispatches the
 * same way, so this needs no broker.
 */
@QuarkusTest
class WebhookEventConsumerTest {

    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(15);

    /** Long enough that a delivery for a non-terminal event would have landed. */
    private static final Duration SILENCE_WINDOW = Duration.ofSeconds(3);

    @Inject
    @Connector(TestingConnector.CONNECTOR)
    TestingConnector connector;

    @Inject
    WebhookService webhookService;

    @Inject
    EntityManager em;

    private HttpServer server;
    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> failedOnly = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> every = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> legacy = new LinkedBlockingQueue<>();
    private String hookName;

    @BeforeEach
    void startReceiver() throws IOException {
        received.clear();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", this::handle);
        server.createContext("/failed-only", exchange -> record(exchange, failedOnly));
        server.createContext("/every", exchange -> record(exchange, every));
        server.createContext("/legacy", exchange -> record(exchange, legacy));
        server.start();
        hookName = "consumer-hook-" + UUID.randomUUID();
        webhookService.register(new WebhookService.WebhookRegistration(
                hookName, "http://127.0.0.1:" + server.getAddress().getPort() + "/hook", "DONE"));
    }

    @AfterEach
    void stopReceiver() {
        webhookService.unregister(hookName);
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        record(exchange, received);
    }

    private static void record(HttpExchange exchange, BlockingQueue<String> queue) throws IOException {
        queue.offer(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
    }

    /**
     * A delivery counts for GET /api/drain until it ends. The event is marked
     * processed before it is sent, so a pod replaced mid-delivery would lose
     * it: the next pod skips the event.
     */
    @Test
    void aDeliveryCountsUntilItEnds() throws Exception {
        java.util.concurrent.CountDownLatch arrived = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            arrived.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            record(exchange, new LinkedBlockingQueue<>());
        });
        String slow = "slow-hook-" + UUID.randomUUID();
        webhookService.register(new WebhookService.WebhookRegistration(
                slow, "http://127.0.0.1:" + server.getAddress().getPort() + "/slow", "DONE"));
        try {
            TestIncoming<TestEvent> events = connector.incoming("test-events-in");
            events.deliver(new TestEvent(
                    "slow-run-" + UUID.randomUUID(),
                    "LOAD",
                    TestResult.TaskStatus.DONE,
                    "",
                    System.currentTimeMillis()));

            assertTrue(arrived.await(DELIVERY_TIMEOUT.toSeconds(), TimeUnit.SECONDS), "the slow delivery arrived");
            assertTrue(webhookService.deliveriesInFlight() >= 1, "counted while its receiver has not answered");
            release.countDown();
            long deadline = System.nanoTime() + DELIVERY_TIMEOUT.toNanos();
            while (webhookService.deliveriesInFlight() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(0, webhookService.deliveriesInFlight(), "and no longer once it ended");
        } finally {
            release.countDown();
            webhookService.unregister(slow);
        }
    }

    @Test
    void aTerminalEventOnTheChannelCallsTheWebhook() throws Exception {
        TestIncoming<TestEvent> events = connector.incoming("test-events-in");
        String runId = "channel-run-" + UUID.randomUUID();

        events.deliver(new TestEvent(runId, "LOAD", TestResult.TaskStatus.RUNNING, "", System.currentTimeMillis()));
        events.deliver(new TestEvent(runId, "LOAD", TestResult.TaskStatus.DONE, "", System.currentTimeMillis()));

        String delivery = received.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(delivery, "the DONE event read from the channel must call the webhook");
        assertTrue(delivery.contains(runId), "payload must name the run: " + delivery);
        assertTrue(delivery.contains("\"status\":\"DONE\""), "payload was " + delivery);
        assertNull(
                received.poll(SILENCE_WINDOW.toMillis(), TimeUnit.MILLISECONDS), "the RUNNING event must not notify");
    }

    /**
     * The consumer group re-reads the topic from its start when it has no
     * committed offset, and the topic can hold events older than
     * processed_events remembers. Such an event may have notified already, so it
     * must not notify again.
     */
    @Test
    void anEventOlderThanTheLedgerIsSkipped() throws Exception {
        TestIncoming<TestEvent> events = connector.incoming("test-events-in");
        String staleRun = "stale-run-" + UUID.randomUUID();
        String freshRun = "fresh-run-" + UUID.randomUUID();
        long eightDaysAgo = Instant.now().minus(8, ChronoUnit.DAYS).toEpochMilli();

        events.deliver(new TestEvent(staleRun, "LOAD", TestResult.TaskStatus.DONE, "", eightDaysAgo));
        events.deliver(new TestEvent(freshRun, "LOAD", TestResult.TaskStatus.DONE, "", System.currentTimeMillis()));

        String delivery = received.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(delivery, "the fresh DONE event, sent after the stale one, must call the webhook");
        assertTrue(delivery.contains(freshRun), "the stale event must not notify, but this did: " + delivery);
        assertNull(received.poll(SILENCE_WINDOW.toMillis(), TimeUnit.MILLISECONDS), "only the fresh event notifies");
        assertNull(
                em.find(ProcessedEventEntity.class, staleRun + ":DONE"),
                "a skipped event leaves no ledger row for the next sweep to prune");
    }

    @Test
    void aRegistrationGetsOnlyTheEventsItListed() throws Exception {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        String failedHook = "failed-hook-" + UUID.randomUUID();
        String everyHook = "every-hook-" + UUID.randomUUID();
        webhookService.register(new WebhookService.WebhookRegistration(failedHook, base + "/failed-only", "FAILED"));
        webhookService.register(new WebhookService.WebhookRegistration(everyHook, base + "/every", null));
        String legacyHook = "legacy-hook-" + UUID.randomUUID();
        // A row saved before register() validated events, which no accepted token can match.
        QuarkusTransaction.requiringNew()
                .run(() -> em.persist(new WebhookRegistrationEntity(legacyHook, base + "/legacy", "ALL")));
        try {
            TestIncoming<TestEvent> events = connector.incoming("test-events-in");
            String doneRun = "done-run-" + UUID.randomUUID();
            String failedRun = "failed-run-" + UUID.randomUUID();
            events.deliver(new TestEvent(doneRun, "LOAD", TestResult.TaskStatus.DONE, "", System.currentTimeMillis()));
            events.deliver(
                    new TestEvent(failedRun, "LOAD", TestResult.TaskStatus.FAILED, "", System.currentTimeMillis()));

            String failedDelivery = failedOnly.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertNotNull(failedDelivery, "a FAILED registration must get the FAILED event");
            assertTrue(
                    failedDelivery.contains(failedRun), "a FAILED registration got the DONE event: " + failedDelivery);
            assertNull(
                    failedOnly.poll(SILENCE_WINDOW.toMillis(), TimeUnit.MILLISECONDS),
                    "a FAILED registration must not get the DONE event");

            String first = every.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            String second = every.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertNotNull(second, "a registration with no events must get both events");
            assertTrue((first + second).contains(doneRun) && (first + second).contains(failedRun), first + second);

            String legacyFirst = legacy.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            String legacySecond = legacy.poll(DELIVERY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertNotNull(legacySecond, "a stored row with no accepted event must still get both events");
        } finally {
            webhookService.unregister(failedHook);
            webhookService.unregister(everyHook);
            webhookService.unregister(legacyHook);
        }
    }

    @Test
    void anEventThatCanNeverFireIsRefused() {
        assertThrows(
                IllegalArgumentException.class,
                () -> webhookService.register(
                        new WebhookService.WebhookRegistration("typo-hook", "http://127.0.0.1/hook", "DONEE")));
    }
}
