package gr.cytech.sendium.core.outbound;

import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStage.Role;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlAdmissionBatch;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;

/** One bounded collector/writer per PostgreSQL coordinator; no caller waits under shared locks. */
final class PostgresqlAdmissionCoalescer {
    static final int WAITING_CAPACITY = 1000;
    static final long COLLECTION_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private final Object monitor = new Object();
    private final ArrayDeque<Admission> waiting = new ArrayDeque<>();
    private final Function<List<PostgresqlAdmissionBatch.Request>, List<PostgresqlAdmissionBatch.Outcome>> writer;
    private final ScheduledExecutorService executor;
    private final LongSupplier nanoTime;
    private ScheduledFuture<?> scheduled;
    private long generation;
    private boolean immediate;
    private boolean stopped;

    PostgresqlAdmissionCoalescer(
            Function<List<PostgresqlAdmissionBatch.Request>, List<PostgresqlAdmissionBatch.Outcome>> writer) {
        this(writer, Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "outbound-postgresql-admission");
            thread.setDaemon(true);
            return thread;
        }), System::nanoTime);
    }

    /** Package-local clock/scheduler seam for deterministic collection-deadline proof. */
    PostgresqlAdmissionCoalescer(Function<List<PostgresqlAdmissionBatch.Request>, List<PostgresqlAdmissionBatch.Outcome>> writer,
                                 ScheduledExecutorService executor, LongSupplier nanoTime) {
        this.writer = writer;
        this.executor = executor;
        this.nanoTime = nanoTime;
    }

    SourceId admit(PostgresqlAdmissionBatch.Request request) {
        var admission = new Admission(request, nanoTime.getAsLong(), new CompletableFuture<>());
        boolean queued = false;
        try {
            synchronized (monitor) {
                if (stopped) {
                    throw unavailable();
                }
                if (waiting.size() >= WAITING_CAPACITY) {
                    throw new OutboundStorageException(Role.PENDING, CAPACITY_EXCEEDED,
                            "outboundAdmission|error|reason:admissionQueueFull");
                }
                waiting.addLast(admission);
                queued = true;
                if (scheduled == null || (!immediate && waiting.size() >= PostgresqlAdmissionBatch.MAX_SIZE)) {
                    schedule();
                }
            }
        } catch (RuntimeException | Error failure) {
            if (queued) {
                stop(failure);
            }
            throw failure;
        }
        try {
            // join deliberately does not abandon an uncertain in-flight acceptance on interruption.
            return admission.result().join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw (Error) failure.getCause();
        }
    }

    private void schedule() {
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        immediate = waiting.size() >= PostgresqlAdmissionBatch.MAX_SIZE;
        long delay = immediate ? 0 : Math.max(0, COLLECTION_NANOS - (nanoTime.getAsLong() - waiting.getFirst().queuedAt()));
        long ticket = ++generation;
        scheduled = executor.schedule(() -> flush(ticket), delay, TimeUnit.NANOSECONDS);
    }

    private void flush(long ticket) {
        var batch = new ArrayList<Admission>();
        try {
            synchronized (monitor) {
                if (stopped || ticket != generation) {
                    return;
                }
                scheduled = null;
                immediate = false;
                while (!waiting.isEmpty() && batch.size() < PostgresqlAdmissionBatch.MAX_SIZE) {
                    batch.add(waiting.removeFirst());
                }
                if (!waiting.isEmpty()) {
                    schedule();
                }
            }
            var outcomes = writer.apply(batch.stream().map(Admission::request).toList());
            if (outcomes.size() != batch.size()) {
                throw new OutboundStorageException(Role.PENDING, UNAVAILABLE, "outboundAdmission|error|reason:incompleteBatchOutcomes");
            }
            for (int index = 0; index < batch.size(); index++) {
                var outcome = outcomes.get(index);
                if (outcome.failure() == null) {
                    batch.get(index).result().complete(outcome.source());
                } else {
                    batch.get(index).result().completeExceptionally(outcome.failure());
                }
            }
        } catch (RuntimeException | Error failure) {
            batch.forEach(admission -> admission.result().completeExceptionally(failure));
            stop(failure);
        }
    }

    boolean isReady() {
        synchronized (monitor) {
            return !stopped;
        }
    }

    void stop() {
        stop(unavailable());
    }

    private void stop(Throwable failure) {
        List<Admission> rejected;
        synchronized (monitor) {
            stopped = true;
            generation++;
            if (scheduled != null) {
                scheduled.cancel(false);
                scheduled = null;
            }
            rejected = new ArrayList<>(waiting);
            waiting.clear();
            executor.shutdown(); // Do not interrupt a JDBC commit whose result is still needed.
        }
        rejected.forEach(admission -> admission.result().completeExceptionally(failure));
    }

    void awaitStopped() {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {
                        return;
                    }
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static OutboundStorageException unavailable() {
        return new OutboundStorageException(Role.PENDING, UNAVAILABLE, "outboundAdmission|error|reason:notAcceptingAdmissions");
    }

    private record Admission(PostgresqlAdmissionBatch.Request request, long queuedAt, CompletableFuture<SourceId> result) { }
}
