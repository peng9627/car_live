package dev.carlive;

import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 所有副屏操作串行执行。仅允许替换队尾尚未执行的同一手势移动。 */
final class PanelCommands implements Executor, AutoCloseable {
    private static final int CAPACITY = 256;
    // 两个面板各留一次 POINTER_UP 与一次 UP 或 CANCEL。
    private static final int END_SLOTS = 4;
    private final LinkedBlockingDeque<Runnable> pending = new LinkedBlockingDeque<>(CAPACITY);
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            pending, runnable -> {
                Thread thread = new Thread(runnable, "CarLive-panels");
                thread.setDaemon(true);
                return thread;
            });

    // 只读指针标识，不在消费线程可能取走并回收事件后再访问 MotionEvent。
    record Move(Object bridge, int slot, long downTime, int device, int source,
                int firstPointer, int secondPointer, int buttons, int modifiers) {}

    abstract static class Touch implements Runnable {
        private final Move move;
        private final boolean ending;

        Touch(Move move, boolean ending) {
            this.move = move;
            this.ending = ending;
        }

        abstract void dispatch();
        abstract void recycle();

        @Override public final void run() {
            try { dispatch(); }
            finally { recycle(); }
        }
    }

    @Override public synchronized void execute(Runnable command) {
        Touch touch = command instanceof Touch event ? event : null;
        if (touch != null && touch.move != null && pending.peekLast() instanceof Touch last
                && touch.move.equals(last.move) && pending.removeLastOccurrence(last)) {
            // 成功移除才能回收。若已开始执行，照常排入新事件。
            last.recycle();
        }
        try {
            if (pending.remainingCapacity() <= END_SLOTS && (touch == null || !touch.ending)) {
                throw new RejectedExecutionException("副屏指令积压");
            }
            worker.execute(command);
        } catch (RuntimeException rejected) {
            if (touch != null) touch.recycle();
            throw rejected;
        }
    }

    boolean isShutdown() { return worker.isShutdown(); }

    @Override public synchronized void close() {
        for (Runnable command : worker.shutdownNow()) {
            if (command instanceof Touch touch) touch.recycle();
        }
    }
}
