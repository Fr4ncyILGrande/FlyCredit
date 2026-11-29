package it.flycredit;

import it.flycredit.core.CreditStore;
import it.flycredit.core.CreditException;
import java.nio.file.Path;
import java.util.concurrent.*;

public final class DatabaseWorker {
    @FunctionalInterface public interface Operation<T> { T run(CreditStore store) throws Exception; }
    private final Semaphore commands;
    private final int admissionLimit;
    private final ThreadPoolExecutor executor;
    private volatile Thread writerThread;
    private CreditStore store;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    public DatabaseWorker() { this(128, 2048); }
    DatabaseWorker(int commandLimit, int queueLimit) {
        commands = new Semaphore(commandLimit);
        admissionLimit = queueLimit;
        // Apply backpressure before accepting new work. Already accepted reservations must always settle in FIFO order.
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread thread = new Thread(r, "FlyCredit-database");
            thread.setDaemon(true);
            writerThread = thread;
            return thread;
        }) {
            @Override protected void terminated() {
                try { if (store != null) store.close(); closed.complete(null); }
                catch (Exception | Error ex) { closed.completeExceptionally(ex); }
                finally { super.terminated(); }
            }
        };
    }
    private void requireOutsideWriter() {
        if (Thread.currentThread() == writerThread)
            throw new IllegalStateException("A synchronous database lifecycle operation cannot wait on its own writer.");
    }

    public void open(Path path) throws Exception {
        requireOutsideWriter();
        open(path, false).get(15, TimeUnit.SECONDS);
    }
    CompletableFuture<Integer> openAndRecover(Path path) { return open(path, true); }
    private CompletableFuture<Integer> open(Path path, boolean recover) {
        return schedule(() -> {
            if (store != null) throw new IllegalStateException("This database worker is already open.");
            CreditStore opened = new CreditStore(path);
            try {
                int recovered = recover ? opened.recoverSessions() : 0;
                store = opened;
                return recovered;
            } catch (Exception | Error error) {
                try { opened.close(); } catch (Exception closeError) { error.addSuppressed(closeError); }
                throw error;
            }
        });
    }
    // Advisory check for optional sampling. submit still performs admission on its own.
    boolean hasCommandCapacity() {
        return !executor.isShutdown() && commands.availablePermits() > 0 && executor.getQueue().size() < admissionLimit;
    }
    public <T> CompletableFuture<T> submit(Operation<T> operation) {
        if (executor.getQueue().size() >= admissionLimit || !commands.tryAcquire())
            return CompletableFuture.failedFuture(new CreditException("error.busy"));
        // Release before notifying the caller. Cancelling its copy must not cancel the release.
        return enqueue(operation).whenComplete((value, error) -> commands.release()).copy();
    }
    /** Settlements and checkpoints share the writer and run after the operations that created them. */
    public <T> CompletableFuture<T> critical(Operation<T> operation) { return enqueue(operation); }
    private <T> CompletableFuture<T> enqueue(Operation<T> operation) {
        return schedule(() -> {
            if (store == null) throw new IllegalStateException("FlyCredit storage is unavailable.");
            return operation.run(store);
        });
    }
    private <T> CompletableFuture<T> schedule(Callable<T> operation) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try { future.complete(operation.call()); }
                catch (Exception | Error ex) {
                    future.completeExceptionally(ex);
                    if (ex instanceof VirtualMachineError fatal) throw fatal;
                }
            });
        } catch (RejectedExecutionException ex) { future.completeExceptionally(ex); }
        return future;
    }
    public void close() throws Exception {
        requireOutsideWriter();
        executor.shutdown();
        long completed;
        do {
            completed = executor.getCompletedTaskCount();
            try { closed.get(15, TimeUnit.SECONDS); return; }
            catch (TimeoutException timeout) {
                if (executor.getCompletedTaskCount() == completed) throw timeout;
            }
        } while (true);
    }
}
