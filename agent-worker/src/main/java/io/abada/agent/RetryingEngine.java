package io.abada.agent;

import io.abada.worker.AgentAttemptMetadata;
import io.abada.worker.AgentStep;
import io.abada.worker.LockedExternalTask;
import io.abada.worker.RequestOptions;
import io.abada.worker.ToolCredential;
import io.abada.worker.WorkerProtocolException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Repeats an engine call that failed in transit (M7 C3).
 *
 * <p>An engine replica that stops or is replaced closes its connections. Without a retry,
 * a result reported at that moment is lost and the model is called again. Only calls the
 * engine deduplicates are repeated: reports carry an idempotency key, a step is identified
 * by its attempt, sequence and digest, and the reads change nothing. {@code fetchAndLock}
 * is not repeated (the poll loop runs again anyway), and {@code extendLock} is left to the
 * heartbeat, which must not block the heartbeats of other tasks.
 */
final class RetryingEngine implements AgentWorkerMain.Engine {
    private static final System.Logger LOG = System.getLogger(RetryingEngine.class.getName());
    private static final long FIRST_PAUSE_MS = 200;
    private static final long MAX_PAUSE_MS = 2_000;

    private final AgentWorkerMain.Engine delegate;
    private final Duration budget;

    /** @param budget how long one call may keep retrying; well below the lock duration */
    RetryingEngine(AgentWorkerMain.Engine delegate, Duration budget) {
        this.delegate = delegate;
        this.budget = budget;
    }

    /** The request may not have reached a live engine: no answer, or a proxy without a backend. */
    static boolean isTransient(RuntimeException exception) {
        return exception instanceof WorkerProtocolException failure
                && ("NETWORK_ERROR".equals(failure.code())
                        || failure.status() == 502 || failure.status() == 503 || failure.status() == 504);
    }

    private <T> T retry(String operation, LockedExternalTask task, Supplier<T> call) {
        long deadline = System.nanoTime() + budget.toNanos();
        long pause = FIRST_PAUSE_MS;
        while (true) {
            try {
                return call.get();
            } catch (WorkerProtocolException failure) {
                if (!isTransient(failure) || System.nanoTime() + Duration.ofMillis(pause).toNanos() > deadline) {
                    throw failure;
                }
                LOG.log(System.Logger.Level.INFO, "agent_engine_call_retried operation={0} task_id={1} status={2} code={3}",
                        operation, task.id(), failure.status(), failure.code());
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
                pause = Math.min(MAX_PAUSE_MS, pause * 2);
            }
        }
    }

    private void retry(String operation, LockedExternalTask task, Runnable call) {
        retry(operation, task, () -> {
            call.run();
            return null;
        });
    }

    @Override
    public List<LockedExternalTask> fetchAndLock(int maxTasks) {
        return delegate.fetchAndLock(maxTasks);
    }

    @Override
    public void extendLock(LockedExternalTask task, Duration lockDuration) {
        delegate.extendLock(task, lockDuration);
    }

    @Override
    public void complete(LockedExternalTask task, Map<String, Object> variables, AgentAttemptMetadata agent,
            RequestOptions options) {
        retry("complete", task, () -> delegate.complete(task, variables, agent, options));
    }

    @Override
    public void fail(LockedExternalTask task, String message, String details, int retries, Duration retryTimeout,
            AgentAttemptMetadata agent, boolean deferred, RequestOptions options) {
        retry("failure", task,
                () -> delegate.fail(task, message, details, retries, retryTimeout, agent, deferred, options));
    }

    @Override
    public void failWithCode(LockedExternalTask task, String code, String message, String details,
            AgentAttemptMetadata agent, RequestOptions options) {
        retry("failure", task, () -> delegate.failWithCode(task, code, message, details, agent, options));
    }

    @Override
    public AgentStep recordStep(LockedExternalTask task, int attempt, int sequence, String kind, String state,
            String toolRef, Object request, Object result, String errorType, String model, Integer promptTokens,
            Integer completionTokens) {
        return retry("step", task, () -> delegate.recordStep(task, attempt, sequence, kind, state, toolRef, request,
                result, errorType, model, promptTokens, completionTokens));
    }

    @Override
    public ToolCredential toolCredential(LockedExternalTask task, String server) {
        return retry("tool-credential", task, () -> delegate.toolCredential(task, server));
    }

    @Override
    public byte[] downloadFile(LockedExternalTask task, String fileId, long maxBytes) {
        return retry("file", task, () -> delegate.downloadFile(task, fileId, maxBytes));
    }
}
