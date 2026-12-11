package com.bmscomp.kates.resilience;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import com.bmscomp.kates.api.ApiError;
import com.bmscomp.kates.audit.Audited;
import com.bmscomp.kates.chaos.FaultLimits;
import com.bmscomp.kates.chaos.FaultSpec;
import com.bmscomp.kates.chaos.ProbeSpec;
import com.bmscomp.kates.disruption.DisruptionConcurrencyGuard;
import com.bmscomp.kates.disruption.DisruptionPlan;
import com.bmscomp.kates.disruption.DisruptionSafetyGuard;
import com.bmscomp.kates.domain.TestSpec;
import com.bmscomp.kates.security.Scopes;

/**
 * REST endpoint for combined resilience testing (performance + chaos + probes).
 */
@RolesAllowed(Scopes.READ)
@Path("/api/resilience")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Resilience")
public class ResilienceResource {

    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(ResilienceResource.class);

    @Inject
    ResilienceOrchestrator orchestrator;

    @Inject
    com.bmscomp.kates.engine.TestOrchestrator testOrchestrator;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    com.bmscomp.kates.engine.KatesExecutor executor;

    @Inject
    FaultLimits faultLimits;

    @Inject
    com.bmscomp.kates.engine.SpecLimits specLimits;

    @Inject
    DisruptionSafetyGuard safetyGuard;

    @Inject
    DisruptionConcurrencyGuard concurrencyGuard;

    /**
     * A 400 naming each parameter of the chaos spec outside the chaos limits,
     * or empty when all are within them. Asked before the stream starts: the
     * coordinator refuses such a fault too, but only after the benchmark has
     * run for steadyStateSec, and as a report with status ERROR.
     */
    private Optional<Response> outsideLimits(FaultSpec chaosSpec) {
        Map<String, String> found = faultLimits.violations(chaosSpec);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        String message = found.entrySet().stream()
                .map(e -> "chaosSpec." + e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining("; "));
        return Optional.of(Response.status(400)
                .entity(ApiError.validationFailed(message, found))
                .build());
    }

    /**
     * A 400 naming each value of the testRequest's spec outside the limits
     * TestSpec sets, or empty when all are within them. POST /api/tests checks
     * its spec by bean validation, which can't run on the whole testRequest
     * here: it would also require the request's own type, which a scenario
     * with a type of its own goes without. So the spec is checked on its own,
     * and keyed by field name, as bean validation keys it. A scenario's specs
     * are refusal()'s to check, as on POST /api/tests.
     */
    private Optional<Response> outsideSpecLimits(TestSpec spec) {
        Map<String, String> found = specLimits.violations(spec);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        String message = found.entrySet().stream()
                .map(e -> "spec." + e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining("; "));
        return Optional.of(Response.status(400)
                .entity(ApiError.validationFailed(message, found))
                .build());
    }

    /**
     * Starts the test and answers with its stream, or 503 during a drain.
     * The test is counted as fault work until the orchestrator is done with
     * it, and not until its answer is written: a client that goes away ends
     * the stream, while the run goes on and still injects and undoes its
     * fault.
     */
    private Response start(ResilienceTestRequest request, String scenarioId) {
        if (!concurrencyGuard.enter()) {
            return com.bmscomp.kates.api.DrainResource.refused(DisruptionConcurrencyGuard.DRAINING);
        }
        java.util.concurrent.CompletableFuture<ResilienceReport> future;
        try {
            future = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> orchestrator.execute(request), executor.get());
        } catch (RuntimeException e) {
            concurrencyGuard.exit();
            throw e;
        }
        future.whenComplete((report, failure) -> concurrencyGuard.exit());
        StreamingOutput stream = os -> stream(future, scenarioId, os);
        return Response.ok(stream).build();
    }

    private void stream(
            java.util.concurrent.CompletableFuture<ResilienceReport> future,
            String scenarioId,
            java.io.OutputStream os) {
        while (!future.isDone()) {
            try {
                os.write(" ".getBytes());
                os.flush();
                // Up to 10 s until the next space, so the report goes out as soon as the run ends.
                future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
                // Still running, or failed: the get() below logs a failure.
            } catch (Exception e) {
                // The client is gone. The run is not stopped by it.
                return;
            }
        }

        try {
            ResilienceReport report = future.get();
            Object payload = scenarioId != null ? Map.of("scenario", scenarioId, "report", report) : report;
            // writeValue flushes and closes the stream, which ends the
            // answer; a flush after it would throw "Stream is closed".
            objectMapper.writeValue(os, payload);
        } catch (Exception e) {
            LOG.error("Failed to execute resilience test", e);
        }
    }

    /**
     * A 400 naming each value of the test request's spec outside its limits,
     * or else each field the run could not apply, or empty when there is
     * none. The spec limits come first, as on POST /api/tests, where bean
     * validation answers before the orchestrator is asked. Asked before the
     * stream starts: once the keep-alive bytes have gone out the status is
     * 200, and a test request the orchestrator refuses could only end the
     * report as ERROR.
     */
    private Optional<Response> refused(com.bmscomp.kates.domain.CreateTestRequest testRequest) {
        return outsideSpecLimits(testRequest.getSpec())
                .or(() -> testOrchestrator
                        .refusal(testRequest)
                        .map(refusal -> Response.status(400)
                                .entity(ApiError.validationFailed(refusal.getMessage(), refusal.getFieldErrors()))
                                .build()));
    }

    /**
     * A 400 naming targetLabel when the fault's selector doesn't parse, or
     * empty when it does. Asked before the stream starts: the fault parses it
     * only as it goes in, after the benchmark has run for steadyStateSec, and
     * the report then ends CHAOS_FAILED.
     */
    private static Optional<Response> unparsedTargetLabel(FaultSpec chaosSpec) {
        try {
            com.bmscomp.kates.chaos.ParsedLabelSelector.parse(chaosSpec.targetLabel());
            return Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.of(Response.status(400)
                    .entity(ApiError.validationFailed(
                            "targetLabel: " + e.getMessage(), Map.of("targetLabel", e.getMessage())))
                    .build());
        }
    }

    /**
     * A 409 while another disruption holds the cluster, or a 400 naming each
     * reason the safety guard refuses the fault, counted as a one-step plan,
     * or empty. Asked last, since it reads the cluster, and before the stream
     * starts. The run takes the lease itself, just before the fault goes in.
     */
    private Optional<Response> unsafeOrBusy(FaultSpec chaosSpec) {
        if (concurrencyGuard.isDraining()) {
            return Optional.of(com.bmscomp.kates.api.DrainResource.refused(DisruptionConcurrencyGuard.DRAINING));
        }
        String target = concurrencyGuard.currentTarget();
        if (concurrencyGuard.isBusy(target)) {
            return Optional.of(Response.status(409)
                    .entity(ApiError.of(
                            409,
                            "Conflict",
                            "Another disruption is running against " + target + ", so no fault was injected"))
                    .build());
        }
        // A resilience fault is never aimed at a topic's leader, so
        // targetTopic is dropped: the guard would count the leader instead.
        DisruptionPlan plan = new DisruptionPlan();
        plan.setName("resilience");
        plan.setSteps(List.of(new DisruptionPlan.DisruptionStep(
                "chaosSpec", chaosSpec.toBuilder().targetTopic("").build(), 0, 0, false)));
        DisruptionSafetyGuard.ValidationResult validation = safetyGuard.validatePlan(plan);
        if (validation.safe()) {
            return Optional.empty();
        }
        return Optional.of(Response.status(400)
                .entity(ApiError.of(
                        400, "Bad Request", "No fault was injected: " + String.join("; ", validation.errors())))
                .build());
    }

    @Audited(action = "RUN", type = "resilience")
    @RolesAllowed(Scopes.CHAOS_RUN)
    @POST
    @Operation(
            summary = "Execute a resilience test",
            description = "Runs a combined performance + chaos test with probe evaluation and returns impact analysis")
    @APIResponse(responseCode = "200", description = "Resilience test report with probe results and RTO")
    @APIResponse(
            responseCode = "400",
            description = "Invalid request, including a testRequest with no type, a testRequest spec value outside"
                    + " its limits, a testRequest spec field the test type or backend cannot apply, or a chaosSpec"
                    + " parameter outside the chaos limits, a probe intervalSec under 1, or a steadyStateSec,"
                    + " maxRecoveryWaitSec or probe timeoutSec outside 0 to the chaos duration limit, where fieldErrors names"
                    + " each field; or a chaosSpec the safety guard refuses, such as one that would hit every broker")
    @APIResponse(
            responseCode = "409",
            description = "Another disruption is running against this cluster; no test is started")
    @APIResponse(
            responseCode = "503",
            description = "The Kates API is draining, see PUT /api/drain; no test is started. Retry-After says when to"
                    + " try again")
    public Response executeResilienceTest(ResilienceTestRequest request) {
        if (request.getTestRequest() == null) {
            return Response.status(400)
                    .entity(ApiError.of(400, "Bad Request", "Field 'testRequest' is required"))
                    .build();
        }
        if (request.getChaosSpec() == null) {
            return Response.status(400)
                    .entity(ApiError.of(400, "Bad Request", "Field 'chaosSpec' is required"))
                    .build();
        }

        Optional<Response> refused = refused(request.getTestRequest());
        if (refused.isPresent()) {
            return refused.get();
        }
        Optional<Response> outsideLimits = outsideLimits(request.getChaosSpec());
        if (outsideLimits.isPresent()) {
            return outsideLimits.get();
        }
        Optional<Response> badTimings = badTimings(request);
        if (badTimings.isPresent()) {
            return badTimings.get();
        }
        Optional<Response> unsafeOrBusy = unsafeOrBusy(request.getChaosSpec());
        if (unsafeOrBusy.isPresent()) {
            return unsafeOrBusy.get();
        }

        return start(request, null);
    }

    /**
     * A 400 naming each wait outside its range, or empty when there is none: a
     * probe's intervalSec under 1 (the probe monitor sleeps that long between
     * rounds, so at 0 it ran exec calls into the broker pods back to back for
     * the whole fault), and steadyStateSec, maxRecoveryWaitSec or a probe's
     * timeoutSec past the chaos limits, since the lease is held through each.
     */
    private Optional<Response> badTimings(ResilienceTestRequest request) {
        Map<String, String> found = new LinkedHashMap<>();
        faultLimits.checkWait(found, "steadyStateSec", request.getSteadyStateSec());
        faultLimits.checkWait(found, "maxRecoveryWaitSec", request.getMaxRecoveryWaitSec());
        List<ProbeSpec> probes = request.getProbes() != null ? request.getProbes() : List.of();
        for (int i = 0; i < probes.size(); i++) {
            if (probes.get(i) == null) {
                continue;
            }
            if (probes.get(i).intervalSec() < 1) {
                found.put("probes[" + i + "].intervalSec", "must be at least 1");
            }
            faultLimits.checkWait(
                    found, "probes[" + i + "].timeoutSec", probes.get(i).timeoutSec());
        }
        if (found.isEmpty()) {
            return Optional.empty();
        }
        String message = found.entrySet().stream()
                .map(e -> e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining("; "));
        return Optional.of(Response.status(400)
                .entity(ApiError.validationFailed(message, found))
                .build());
    }

    @GET
    @Path("/scenarios")
    @Operation(
            summary = "List resilience scenarios",
            description =
                    "Returns pre-built resilience test scenarios with appropriate probes for common Kafka failure modes")
    public Response listScenarios() {
        return Response.ok(ResilienceScenarios.listAll()).build();
    }

    @Audited(action = "RUN", type = "resilience")
    @RolesAllowed(Scopes.CHAOS_RUN)
    @POST
    @Path("/scenarios/{id}")
    @Operation(
            summary = "Run a resilience scenario",
            description = "Runs the body's testRequest, a POST /api/tests body, and injects the scenario's fault while"
                    + " it runs, with the scenario's probes. The fault hits one broker pod at random; targetLabel or"
                    + " targetPod in the body picks other pods, and chaosDurationSec sets its length")
    @APIResponse(responseCode = "200", description = "The scenario id and its resilience test report")
    @APIResponse(
            responseCode = "400",
            description = "No testRequest, or the node-maintenance scenario, which can't name the node to drain;"
                    + " or, with fieldErrors naming each field, a testRequest spec value outside its limits, a"
                    + " testRequest spec field the test type or backend cannot apply, a targetLabel that isn't a"
                    + " label selector, or a chaosDurationSec outside the chaos limits; or a fault the safety guard"
                    + " refuses, such as one that would hit every broker")
    @APIResponse(responseCode = "404", description = "Scenario not found")
    @APIResponse(
            responseCode = "409",
            description = "Another disruption is running against this cluster; no test is started")
    @APIResponse(
            responseCode = "503",
            description = "The Kates API is draining, see PUT /api/drain; no test is started. Retry-After says when to"
                    + " try again")
    public Response runScenario(
            @Parameter(description = "Scenario ID") @PathParam("id") String id, Map<String, Object> overrides) {

        var scenario = ResilienceScenarios.findById(id);
        if (scenario == null) {
            return Response.status(404)
                    .entity(ApiError.of(404, "Not Found", "No scenario with ID: " + id))
                    .build();
        }
        // A scenario can't name the node to drain, and Kates sets no
        // TARGET_NODE itself: Litmus node-drain, given none, drains the node
        // of a random pod in any namespace, and on the kubernetes provider an
        // untargeted drain takes a random pod's node. The scenario stays
        // listed, and is refused until Kates can aim a drain at a broker's
        // node.
        if (scenario.disruptionType() == com.bmscomp.kates.chaos.DisruptionType.NODE_DRAIN) {
            return Response.status(400)
                    .entity(ApiError.of(
                            400,
                            "Bad Request",
                            "Scenario " + id + " is listed but not run: a scenario can't name the node to drain, and"
                                    + " Litmus node-drain, given none, drains the node of a random pod in any"
                                    + " namespace. POST /api/resilience takes a NODE_DRAIN with the node in"
                                    + " chaosSpec.envOverrides.TARGET_NODE"))
                    .build();
        }

        ResilienceTestRequest request = new ResilienceTestRequest();
        request.setChaosSpec(ResilienceScenarios.buildFaultSpec(scenario, overrides));
        Optional<Response> refusedFault =
                unparsedTargetLabel(request.getChaosSpec()).or(() -> outsideLimits(request.getChaosSpec()));
        if (refusedFault.isPresent()) {
            return refusedFault.get();
        }
        request.setProbes(scenario.probes());
        request.setSteadyStateSec(scenario.steadyStateSec());
        request.setMaxRecoveryWaitSec(scenario.maxRecoveryWaitSec());

        Object testRequest = overrides != null ? overrides.get("testRequest") : null;
        if (testRequest == null) {
            return Response.status(400)
                    .entity(ApiError.of(
                            400,
                            "Bad Request",
                            "A 'testRequest' override is required when running a scenario. "
                                    + "Include it in the request body to run a combined benchmark + chaos test."))
                    .build();
        }
        // Read by the mapper that reads POST /api/resilience's body, so the
        // same fields count. One that isn't a test request is an
        // IllegalArgumentException, which GlobalExceptionMapper answers 400
        // (Jackson 2 threw one; Jackson 3 throws its own exception).
        try {
            request.setTestRequest(
                    objectMapper.convertValue(testRequest, com.bmscomp.kates.domain.CreateTestRequest.class));
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        Optional<Response> refused = refused(request.getTestRequest());
        if (refused.isPresent()) {
            return refused.get();
        }
        Optional<Response> unsafeOrBusy = unsafeOrBusy(request.getChaosSpec());
        if (unsafeOrBusy.isPresent()) {
            return unsafeOrBusy.get();
        }

        return start(request, id);
    }
}
