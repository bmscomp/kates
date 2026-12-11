package com.bmscomp.kates.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import com.bmscomp.kates.SchedulerOffTestProfile;
import com.bmscomp.kates.domain.TestResult;
import com.bmscomp.kates.domain.TestRun;
import com.bmscomp.kates.domain.TestSpec;
import com.bmscomp.kates.domain.TestType;
import com.bmscomp.kates.service.TestRunRepository;
import com.bmscomp.kates.service.TopicService;
import com.bmscomp.kates.trogdor.TrogdorClient;
import com.bmscomp.kates.trogdor.spec.ConsumeBenchSpec;
import com.bmscomp.kates.trogdor.spec.ProduceBenchSpec;

@QuarkusTest
@TestProfile(SchedulerOffTestProfile.class)
class TestResourceTest {

    @InjectMock
    @RestClient
    TrogdorClient trogdorClient;

    @InjectMock
    TopicService topicService;

    @InjectSpy
    TestRunRepository repository;

    @Inject
    EntityManager em;

    @BeforeEach
    void setUp() {
        doNothing().when(topicService).createTopic(anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void listTestsReturnsPagedResponse() {
        given().when()
                .get("/api/tests")
                .then()
                .statusCode(200)
                .body("items", notNullValue())
                .body("page", is(0))
                .body("size", is(50))
                .body("total", greaterThanOrEqualTo(0));
    }

    @Test
    void listTestsAcceptsPagination() {
        given().queryParam("page", 0)
                .queryParam("size", 10)
                .when()
                .get("/api/tests")
                .then()
                .statusCode(200)
                .body("page", is(0))
                .body("size", is(10));
    }

    @Test
    void listTestsWithInvalidTypeReturns400() {
        given().queryParam("type", "INVALID")
                .when()
                .get("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Bad Request"))
                .body("message", containsString("INVALID"));
    }

    @Test
    void getTestTypesReturnsAllTypes() {
        given().when()
                .get("/api/tests/types")
                .then()
                .statusCode(200)
                .body("$", hasSize(com.bmscomp.kates.domain.TestType.values().length))
                .body(
                        "$",
                        hasItems(
                                "LOAD",
                                "STRESS",
                                "SPIKE",
                                "ENDURANCE",
                                "VOLUME",
                                "CAPACITY",
                                "ROUND_TRIP",
                                "INTEGRITY",
                                "TUNE_REPLICATION",
                                "TUNE_ACKS",
                                "TUNE_BATCHING",
                                "TUNE_COMPRESSION",
                                "TUNE_PARTITIONS"));
    }

    /**
     * The message names the field, as fieldErrors does, for clients that
     * print only the message, such as the CLI.
     */
    @Test
    void createTestRequiresType() {
        given().contentType("application/json")
                .body("{}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", is(java.util.Map.of("type", "Test type is required")))
                .body("message", is("type: Test type is required"));
    }

    /**
     * A value outside the limits TestSpec sets is named in the message, with
     * its reason. The message said only "Request validation failed", so
     * kates test create, which prints the message alone, never said which
     * field to change. The reason depends on the JVM's locale, so it is read
     * back from fieldErrors.
     */
    @Test
    void aValueOutsideItsLimitsIsNamedInTheMessage() {
        var answer = given().contentType("application/json")
                .body("{\"type\": \"STRESS\", \"backend\": \"trogdor\", \"spec\": {\"numProducers\": 1000}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", aMapWithSize(1))
                .extract()
                .jsonPath();

        assertEquals("numProducers: " + answer.getString("fieldErrors.numProducers"), answer.getString("message"));
        verifyNoInteractions(trogdorClient);
    }

    @Test
    void getUnknownTestReturns404() {
        given().when().get("/api/tests/nonexistent").then().statusCode(404).body("error", is("Not Found"));
    }

    @Test
    void deleteUnknownTestReturns404() {
        given().when().delete("/api/tests/nonexistent").then().statusCode(404).body("error", is("Not Found"));
    }

    @Test
    void deleteRemovesTheRunWithItsResults() {
        var result = new TestResult().withTaskId("t-done").withStatus(TestResult.TaskStatus.DONE);
        var run = new TestRun(TestType.LOAD, null)
                .withStatus(TestResult.TaskStatus.DONE)
                .withBackend("native")
                .withResults(List.of(result));
        repository.save(run);

        given().when().delete("/api/tests/" + run.getId()).then().statusCode(204);

        given().when().get("/api/tests/" + run.getId()).then().statusCode(404);
        given().when().delete("/api/tests/" + run.getId()).then().statusCode(404);
    }

    @Test
    void createTestReturns202Accepted() {
        tools.jackson.databind.ObjectMapper mapper = new JsonMapper();
        when(trogdorClient.createTask(any())).thenReturn(mapper.createObjectNode());

        given().contentType("application/json")
                .body("{\"type\": \"ROUND_TRIP\", \"spec\": {}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(202)
                .body("testType", is("ROUND_TRIP"))
                .body("id", notNullValue())
                .body("status", is("PENDING"));
    }

    /**
     * A request's own fields reach the run, the effective spec shows them, and
     * the request is kept beside it. The Trogdor mock refuses every task, so the
     * run fails at submission and gives back its concurrency permit at once.
     */
    @Test
    void requestedFieldsReachTheRunAndTheRequestIsKept() {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        String id = given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"spec\": {"
                        + "\"targetThroughput\": 2000, \"consumerGroup\": \"perf-cg\","
                        + " \"fetchMinBytes\": 65536, \"enableIdempotence\": false}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(202)
                .body("spec.throughput", is(2000))
                .body("spec.targetThroughput", is(2000))
                .body("spec.consumerGroup", is("perf-cg"))
                .body("spec.fetchMinBytes", is(65536))
                .body("spec.enableIdempotence", is(false))
                .body("spec.numRecords", is(1000000))
                .body("requestedSpec.size()", is(4))
                .body("requestedSpec.targetThroughput", is(2000))
                .body("requestedSpec.enableIdempotence", is(false))
                .extract()
                .path("id");

        // What the backend was handed: the rate, the group and the client settings.
        var captor = ArgumentCaptor.forClass(TrogdorClient.CreateTaskRequest.class);
        verify(trogdorClient, timeout(5000).times(2)).createTask(captor.capture());
        var produce = (ProduceBenchSpec) captor.getAllValues().get(0).getSpec();
        var consume = (ConsumeBenchSpec) captor.getAllValues().get(1).getSpec();
        assertEquals(2000, produce.getTargetMessagesPerSec());
        assertEquals("false", produce.getProducerConf().get("enable.idempotence"));
        assertEquals("perf-cg", consume.getConsumerGroup());
        assertEquals("65536", consume.getConsumerConf().get("fetch.min.bytes"));

        awaitStatus(id, "FAILED");
        given().when()
                .get("/api/tests/" + id)
                .then()
                .statusCode(200)
                .body("spec.consumerGroup", is("perf-cg"))
                .body("requestedSpec.size()", is(4))
                .body("requestedSpec.consumerGroup", is("perf-cg"))
                .body("requestedSpec.fetchMinBytes", is(65536))
                .body("requestedSpec", not(hasKey("numRecords")));
    }

    @Test
    void aRequestWithoutASpecKeepsAnEmptyOne() {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        String id = given().contentType("application/json")
                .body("{\"type\": \"VOLUME\", \"backend\": \"trogdor\"}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(202)
                .extract()
                .path("id");

        awaitStatus(id, "FAILED");
        given().when()
                .get("/api/tests/" + id)
                .then()
                .statusCode(200)
                .body("requestedSpec", anEmptyMap())
                .body("spec.recordSize", is(10240));
    }

    @Test
    void aRunStoredBeforeTheRequestWasKeptHasNone() {
        TestRun old = new TestRun(TestType.LOAD, new TestSpec()).withStatus(TestResult.TaskStatus.DONE);
        repository.save(old);

        given().when()
                .get("/api/tests/" + old.getId())
                .then()
                .statusCode(200)
                .body("spec", notNullValue())
                .body("$", not(hasKey("requestedSpec")));
    }

    @Test
    void aFieldTheTypeCannotApplyIsRefusedByName() {
        given().contentType("application/json")
                .body(
                        "{\"type\": \"STRESS\", \"backend\": \"trogdor\", \"spec\": {\"consumerGroup\": \"perf-cg\", \"enableCrc\": true}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors.consumerGroup", containsString("STRESS starts no consumer"))
                .body("fieldErrors.enableCrc", containsString("only an INTEGRITY run"))
                .body("message", containsString("spec.consumerGroup"));
        verifyNoInteractions(trogdorClient);
    }

    /**
     * The spec a run shows is valid input: sent back as a request, the way
     * kates replay did with every run, it starts a run of the same type. It
     * used to carry every field at its Java default, enableCrc true and the
     * fetch settings among them, and the backend refused those for every type
     * but INTEGRITY.
     */
    @ParameterizedTest
    @EnumSource(TestType.class)
    void theSpecARunShowsCanBeSentBack(TestType type) {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        String id = given().contentType("application/json")
                .body("{\"type\": \"" + type + "\", \"backend\": \"trogdor\", \"spec\": {\"numRecords\": 1000}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(202)
                .extract()
                .path("id");
        awaitStatus(id, "FAILED");
        java.util.Map<String, Object> spec = given().when()
                .get("/api/tests/" + id)
                .then()
                .statusCode(200)
                .extract()
                .path("spec");

        String again = given().contentType("application/json")
                .body(java.util.Map.of("type", type.name(), "backend", "trogdor", "spec", spec))
                .when()
                .post("/api/tests")
                .then()
                .statusCode(202)
                .body("requestedSpec", is(spec))
                .extract()
                .path("id");
        awaitStatus(again, "FAILED");
    }

    /**
     * The timeout reaper fails a run that outlives its duration, and a run
     * set to last longer than kates.engine.max-duration-ms would outlive the
     * reaper's ceiling: it is refused rather than started and cut short.
     */
    @Test
    void aRunSetToLastLongerThanTheLimitIsRefused() {
        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"spec\": {\"durationMs\": 7200001}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors.durationMs", containsString("kates.engine.max-duration-ms"))
                .body("message", containsString("spec.durationMs: the run is set to last 7200001 ms"));
        verifyNoInteractions(trogdorClient);
    }

    @Test
    void anEmptyConsumerGroupIsRefused() {
        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"spec\": {\"consumerGroup\": \" \"}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("fieldErrors.consumerGroup", notNullValue());
        verifyNoInteractions(trogdorClient);
    }

    /**
     * A scenario's base spec and phase specs are held to the limits the
     * request's own spec is, each value keyed by its path in the scenario, as
     * the fields its phases could not apply are. Bean validation stopped at
     * the request's own spec, so such a value went into the run: a numRecords
     * of 0 sent nothing, and a topic Kafka cannot create failed the run. The
     * Trogdor mock refuses every task, so a run the check let through would
     * fail at submission and give back its permit.
     */
    @Test
    void aScenarioSpecValueOutsideItsLimitsIsRefusedByItsPath() {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"scenario\": {\"baseSpec\": {\"acks\": \"2\"},"
                        + " \"phases\": [{\"name\": \"steady\", \"phaseType\": \"STEADY\", \"durationMs\": 60000,"
                        + " \"spec\": {\"numRecords\": 0, \"topic\": \"not a topic!\"}}]}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", aMapWithSize(3))
                .body("fieldErrors.'baseSpec.acks'", is("acks must be one of: all, -1, 0, 1"))
                .body("fieldErrors", hasKey("phases[0].spec.numRecords"))
                .body("fieldErrors.'phases[0].spec.topic'", is("topic must be a legal Kafka topic name"))
                .body(
                        "message",
                        org.hamcrest.Matchers.startsWith("scenario.baseSpec.acks: acks must be one of: all, -1, 0, 1;"
                                + " scenario.phases[0].spec.numRecords: "));
        verifyNoInteractions(trogdorClient);
    }

    /**
     * As with the request's own spec, a scenario's values outside their
     * limits are answered first, and on their own: the fields its phases could
     * not apply, here a SPIKE phase's rate and a consumer group no phase
     * reads, are named once the values are within them.
     */
    @Test
    void aScenarioSpecsLimitsAreCheckedBeforeWhatItsPhasesCouldNotApply() {
        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"scenario\": {\"baseSpec\":"
                        + " {\"numRecords\": 0, \"consumerGroup\": \"perf-cg\"}, \"phases\": [{\"name\": \"burst\","
                        + " \"phaseType\": \"SPIKE\", \"durationMs\": 60000, \"spec\": {\"throughput\": 500}}]}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("fieldErrors", aMapWithSize(1))
                .body("fieldErrors", hasKey("baseSpec.numRecords"));
        verifyNoInteractions(trogdorClient);
    }

    /**
     * The request's own spec is still held to its limits by bean validation,
     * which answers first and keys each value by its field name, in a request
     * with a scenario too.
     */
    @Test
    void theRequestsOwnSpecIsStillKeyedByFieldName() {
        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"spec\": {\"numRecords\": 0}, \"scenario\":"
                        + " {\"phases\": [{\"name\": \"steady\", \"phaseType\": \"STEADY\", \"durationMs\": 60000,"
                        + " \"spec\": {\"topic\": \"not a topic!\"}}]}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("message", org.hamcrest.Matchers.startsWith("numRecords: "))
                .body("fieldErrors", aMapWithSize(1))
                .body("fieldErrors", hasKey("numRecords"));
        verifyNoInteractions(trogdorClient);
    }

    /** A scenario in a bulk request is held to the same limits, and refused in its own entry. */
    @Test
    void aBulkRequestsScenarioIsHeldToTheSameLimits() {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        given().contentType("application/json")
                .body("[{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"scenario\": {\"phases\": [{\"name\":"
                        + " \"steady\", \"phaseType\": \"STEADY\", \"durationMs\": 60000,"
                        + " \"spec\": {\"topic\": \"not a topic!\"}}]}}]")
                .when()
                .post("/api/tests/bulk")
                .then()
                .statusCode(202)
                .body("runs[0].id", nullValue())
                .body("runs[0].error", is("scenario.phases[0].spec.topic: topic must be a legal Kafka topic name"));
        verifyNoInteractions(trogdorClient);
    }

    /**
     * A null where a scenario phase should be is refused by its index. The
     * checks of the phases read every one, so they threw on it, and the
     * answer was a 500.
     */
    @Test
    void aNullScenarioPhaseIsRefusedByItsIndex() {
        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"scenario\": {\"phases\": [null]}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", hasKey("phases[0]"))
                .body("message", containsString("scenario.phases[0]: null is not a phase;"));
        verifyNoInteractions(trogdorClient);
    }

    /**
     * A rate is -1, which is unlimited, or 1 or more. Both benchmark backends
     * ran a rate below 1 unthrottled, so a 0 ran flat out, and TestSpec's
     * {@code @Min(-1)} let it through, although its message said only -1 or a
     * positive rate would do.
     */
    @Test
    void aRateOfZeroIsRefusedByName() {
        // A request the check lets through fails at submission and frees its permit.
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\","
                        + " \"spec\": {\"throughput\": 0, \"targetThroughput\": 0}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors.throughput", is("throughput must be -1 (unlimited) or positive"))
                .body("fieldErrors.targetThroughput", is("targetThroughput must be -1 (unlimited) or positive"));
        verify(trogdorClient, never()).createTask(any());
    }

    /**
     * A phase's own targetThroughput and durationMs are not spec fields, and
     * nothing held them to a limit: a targetThroughput of 0 ran the phase
     * unthrottled, and a durationMs of 500 ran it for half a second. Each is
     * refused by its path in the scenario.
     */
    @Test
    void aPhasesOwnRateOrDurationOutsideItsLimitsIsRefusedByItsPath() {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));

        given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"scenario\": {\"phases\": ["
                        + "{\"name\": \"steady\", \"phaseType\": \"STEADY\", \"targetThroughput\": 0},"
                        + " {\"name\": \"cooldown\", \"phaseType\": \"COOLDOWN\", \"durationMs\": 500}]}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", hasKey("phases[0].targetThroughput"))
                .body("fieldErrors", hasKey("phases[1].durationMs"))
                .body(
                        "message",
                        containsString("scenario.phases[0].targetThroughput: phase steady sets targetThroughput 0;"))
                .body("message", containsString("scenario.phases[1].durationMs: phase cooldown sets durationMs 500;"));
        verify(trogdorClient, never()).createTask(any());
    }

    /**
     * The run stores the scenario's name in 128 characters. A longer one
     * failed the save as the run was registered, and the answer was a 400
     * whose message, "Error invoking subclass method", named none of it.
     */
    @Test
    void aScenarioNameLongerThanTheRunStoresIsRefused() {
        given().contentType("application/json")
                .body(scenario("x".repeat(129), "steady"))
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", hasKey("name"))
                .body(
                        "message",
                        is("scenario.name: a scenario's name is stored in 128 characters at most, and this one has"
                                + " 129; shorten it"));
        verifyNoInteractions(trogdorClient);
    }

    /**
     * The ids of a phase's tasks hold its name, and the run stores an id in
     * 128 characters. A name that made one longer failed the save after the
     * tasks had started: the answer was a 500, and the tasks ran their course
     * with nothing recorded.
     */
    @Test
    void aPhaseNameLongerThanItsTasksIdsHoldIsRefused() {
        given().contentType("application/json")
                .body(scenario("payments", "x".repeat(112)))
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", hasKey("phases[0].name"))
                .body("message", containsString("scenario.phases[0].name: a phase's name is 100 characters at most,"));
        verifyNoInteractions(trogdorClient);
    }

    /** A LOAD scenario of one STEADY phase, on the trogdor backend these tests mock. */
    private static java.util.Map<String, Object> scenario(String name, String phaseName) {
        return java.util.Map.of(
                "type",
                "LOAD",
                "backend",
                "trogdor",
                "scenario",
                java.util.Map.of(
                        "name",
                        name,
                        "type",
                        "LOAD",
                        "phases",
                        List.of(java.util.Map.of("name", phaseName, "phaseType", "STEADY", "durationMs", 60_000))));
    }

    private static final String FLAT_LOAD = "{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"spec\": {}}";

    private static final String SCENARIO = "{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"scenario\": {"
            + "\"baseSpec\": {}, \"phases\": [{\"name\": \"steady\", \"phaseType\": \"STEADY\","
            + " \"durationMs\": 60000}]}}";

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static io.restassured.response.Response postWithKey(String key, String body) {
        return given().contentType("application/json")
                .header("Idempotency-Key", key)
                .body(body)
                .when()
                .post("/api/tests");
    }

    private void refuseTasks() {
        when(trogdorClient.createTask(any())).thenThrow(new IllegalStateException("no coordinator in tests"));
    }

    private long handlerAuditRows(String runId) {
        return QuarkusTransaction.requiringNew()
                .call(() -> em.createQuery(
                                "SELECT COUNT(a) FROM AuditEventEntity a WHERE a.action = 'CREATE' AND a.target = :id",
                                Long.class)
                        .setParameter("id", runId)
                        .getSingleResult());
    }

    @Test
    void aRepeatedKeyAnswersTheFirstRunWithoutAnotherHandlerAuditRow() {
        refuseTasks();
        String key = newKey();

        String id = postWithKey(key, FLAT_LOAD)
                .then()
                .statusCode(202)
                .body("clientKey", is(key))
                .extract()
                .path("id");
        postWithKey(key, FLAT_LOAD).then().statusCode(200).body("id", is(id)).body("clientKey", is(key));

        assertEquals(1, handlerAuditRows(id));
    }

    @Test
    void differentKeysStartTwoRuns() {
        refuseTasks();

        String first = postWithKey(newKey(), FLAT_LOAD)
                .then()
                .statusCode(202)
                .extract()
                .path("id");
        String second = postWithKey(newKey(), FLAT_LOAD)
                .then()
                .statusCode(202)
                .extract()
                .path("id");

        org.junit.jupiter.api.Assertions.assertNotEquals(first, second);
    }

    /** A loser past the lookup would reach the unique column and answer 500. */
    @Test
    void twoThreadsWithOneKeyStartOneRun() throws Exception {
        refuseTasks();
        String key = newKey();
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<io.restassured.response.Response>> posts = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            posts.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return postWithKey(key, FLAT_LOAD);
            }));
        }
        start.countDown();

        var first = posts.get(0).get();
        var second = posts.get(1).get();

        assertEquals(java.util.Set.of(200, 202), java.util.Set.of(first.statusCode(), second.statusCode()));
        assertEquals(first.<String>path("id"), second.<String>path("id"));
        given().queryParam("clientKey", key).when().get("/api/tests").then().body("total", is(1));
    }

    @Test
    void aScenarioSentTwiceWithOneKeyStartsOneRun() {
        refuseTasks();
        String key = newKey();

        String id = postWithKey(key, SCENARIO)
                .then()
                .statusCode(202)
                .body("clientKey", is(key))
                .extract()
                .path("id");
        postWithKey(key, SCENARIO).then().statusCode(200).body("id", is(id));
    }

    @Test
    void theListFindsARunByItsClientKey() {
        refuseTasks();
        String key = newKey();
        String id = postWithKey(key, FLAT_LOAD).then().statusCode(202).extract().path("id");

        given().queryParam("clientKey", key)
                .when()
                .get("/api/tests")
                .then()
                .statusCode(200)
                .body("total", is(1))
                .body("items.id", org.hamcrest.Matchers.contains(id))
                .body("items[0].clientKey", is(key));
        given().queryParam("clientKey", newKey())
                .when()
                .get("/api/tests")
                .then()
                .statusCode(200)
                .body("total", is(0))
                .body("items", empty());
    }

    /** {@code save} mutates the managed entity, so a write that drops the key would null a column GET reads. */
    @ParameterizedTest
    @ValueSource(strings = {FLAT_LOAD, SCENARIO})
    void theClientKeySurvivesEveryStatusWrite(String body) {
        refuseTasks();
        String key = newKey();
        String id = postWithKey(key, body).then().statusCode(202).extract().path("id");
        awaitStatus(id, "FAILED");

        TestRun whole = repository.findById(id).orElseThrow();
        repository.save(whole.withStatus(TestResult.TaskStatus.RUNNING));
        repository.save(whole.withStatus(TestResult.TaskStatus.DONE));
        given().when().get("/api/tests/" + id).then().body("status", is("DONE")).body("clientKey", is(key));

        // The timeout reaper writes back a run read without its results.
        repository.save(repository.findByClientKey(key).orElseThrow().withStatus(TestResult.TaskStatus.FAILED));
        given().when()
                .get("/api/tests/" + id)
                .then()
                .body("status", is("FAILED"))
                .body("clientKey", is(key));
    }

    /** RestAssured trims the header, and a blank one reaches the API empty. */
    @ParameterizedTest
    @ValueSource(strings = {" ", "tab\tinside"})
    void aBlankOrControlCharacterKeyIsRefusedByName(String key) {
        verifyRefused(key);
    }

    @Test
    void aKeyOver128CharactersIsRefusedByName() {
        verifyRefused("k".repeat(129));
    }

    private void verifyRefused(String key) {
        postWithKey(key, FLAT_LOAD)
                .then()
                .statusCode(400)
                .body("error", is("Validation Failed"))
                .body("fieldErrors", hasKey("Idempotency-Key"));
        verifyNoInteractions(trogdorClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {FLAT_LOAD, SCENARIO})
    void aFailedSaveLeavesTheKeyForTheRetry(String body) {
        refuseTasks();
        String key = newKey();
        doThrow(new IllegalStateException("database blip"))
                .doCallRealMethod()
                .when(repository)
                .save(argThat(run -> key.equals(run.getClientKey())));

        postWithKey(key, body).then().statusCode(500);
        postWithKey(key, body).then().statusCode(202).body("clientKey", is(key));
    }

    @Test
    void anSlaBesideAScenarioIsRefused() {
        given().contentType("application/json")
                .body(SCENARIO.substring(0, SCENARIO.length() - 1) + ", \"sla\": {\"maxP99LatencyMs\": 1}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(400)
                .body("fieldErrors", hasKey("sla"));
        verifyNoInteractions(trogdorClient);
    }

    @Test
    void aFlatRequestsSlaFailsTheReportWhenBreached() {
        refuseTasks();
        String id = given().contentType("application/json")
                .body("{\"type\": \"LOAD\", \"backend\": \"trogdor\", \"spec\": {},"
                        + " \"sla\": {\"maxP99LatencyMs\": 1}}")
                .when()
                .post("/api/tests")
                .then()
                .statusCode(202)
                .body("sla.maxP99LatencyMs", is(1.0f))
                .extract()
                .path("id");
        awaitStatus(id, "FAILED");

        var measured = new TestResult()
                .withTaskId("t-sla")
                .withStatus(TestResult.TaskStatus.DONE)
                .withRecordsSent(1000)
                .withP99LatencyMs(50);
        repository.save(repository
                .findById(id)
                .orElseThrow()
                .withResults(List.of(measured))
                .withStatus(TestResult.TaskStatus.DONE));

        given().when()
                .get("/api/tests/" + id + "/report")
                .then()
                .statusCode(200)
                .body("overallSlaVerdict.passed", is(false));
    }

    private static void awaitStatus(String id, String status) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            String now = given().when().get("/api/tests/" + id).then().extract().path("status");
            if (status.equals(now)) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("run " + id + " never reached " + status);
    }

    @Test
    void cancelAnswersTheStatusItStores() {
        // TaskStatus has no CANCELLED, so a cancelled run is stored FAILED.
        // The answer used to say CANCELLED all the same, and a client that
        // trusted it disagreed with every later read of the run.
        var running = new TestResult().withTaskId("t-running").withStatus(TestResult.TaskStatus.RUNNING);
        var done = new TestResult().withTaskId("t-done").withStatus(TestResult.TaskStatus.DONE);
        var run = new TestRun(TestType.LOAD, null)
                .withStatus(TestResult.TaskStatus.RUNNING)
                .withBackend("native")
                .withResults(List.of(running, done));
        repository.save(run);

        given().when()
                .post("/api/tests/" + run.getId() + "/cancel")
                .then()
                .statusCode(200)
                .body("id", is(run.getId()))
                .body("status", is("FAILED"))
                .body("reason", is("cancelled"));

        TestRun stored = repository.findById(run.getId()).orElseThrow();
        assertEquals(TestResult.TaskStatus.FAILED, stored.getStatus());
        TestResult stopped = stored.getResults().stream()
                .filter(r -> "t-running".equals(r.getTaskId()))
                .findFirst()
                .orElseThrow();
        assertEquals(TestResult.TaskStatus.FAILED, stopped.getStatus());
        assertEquals("Cancelled by user", stopped.getError());
        TestResult finished = stored.getResults().stream()
                .filter(r -> "t-done".equals(r.getTaskId()))
                .findFirst()
                .orElseThrow();
        assertEquals(TestResult.TaskStatus.DONE, finished.getStatus(), "a finished task is left as it ended");

        given().when().post("/api/tests/" + run.getId() + "/cancel").then().statusCode(409);
        given().when().post("/api/tests/no-such-run/cancel").then().statusCode(404);
    }
}
