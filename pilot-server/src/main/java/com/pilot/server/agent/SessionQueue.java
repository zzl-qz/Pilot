package com.pilot.server.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.pilot.server.run.RunStarter;
import com.pilot.server.store.QueuedMessageRepository;

/**
 * 会话级消息队列：普通排队消息、引导消息、暂停状态与版本校验。
 *
 * <p>内存缓存、持久化与分段会话锁全部收敛在本类内部，不向调用方裸露底层队列或监视器对象；
 * 即使并发调用 {@link #forget(String)} 清理内存缓存，同一会话仍始终命中同一把稳定锁。
 */
final class SessionQueue {
    private static final int LOCK_STRIPES = 256;

    private final Object[] locks = IntStream.range(0, LOCK_STRIPES).mapToObj(i -> new Object()).toArray();
    private final ConcurrentMap<String, Deque<String>> inboxes = new ConcurrentHashMap<>();
    private final QueuedMessageRepository repository;
    private final Predicate<String> hasActiveRun;

    SessionQueue(QueuedMessageRepository repository, Predicate<String> hasActiveRun) {
        this.repository = repository;
        this.hasActiveRun = hasActiveRun;
    }

    private Object lockFor(String sessionId) {
        int hash = sessionId == null ? 0 : sessionId.hashCode() & Integer.MAX_VALUE;
        return locks[hash % locks.length];
    }

    /** 仅在持有 {@link #lockFor(String)} 监视器时调用。 */
    private Deque<String> inboxLocked(String sessionId) {
        return inboxes.computeIfAbsent(sessionId, key -> new ArrayDeque<>(repository.load(key)));
    }

    /** 在会话级队列锁内执行多步骤编排（如启动、停止、交接与压缩互斥）。 */
    <T> T withLock(String sessionId, Supplier<T> action) {
        synchronized (lockFor(sessionId)) {
            return action.get();
        }
    }

    void withLock(String sessionId, Runnable action) {
        synchronized (lockFor(sessionId)) {
            action.run();
        }
    }

    /** 在会话级队列锁内直接访问底层队列并执行交接或原子编辑。 */
    <T> T withQueue(String sessionId, Function<Deque<String>, T> action) {
        synchronized (lockFor(sessionId)) {
            return action.apply(inboxLocked(sessionId));
        }
    }

    void runWithQueue(String sessionId, Consumer<Deque<String>> action) {
        synchronized (lockFor(sessionId)) {
            action.accept(inboxLocked(sessionId));
        }
    }

    /** 只有存在活动运行时才入队；检查和入队在同一把会话锁内。 */
    boolean enqueue(String sessionId, String encoded) {
        synchronized (lockFor(sessionId)) {
            if (!hasActiveRun.test(sessionId)) {
                return false;
            }
            Deque<String> queue = inboxLocked(sessionId);
            queue.offer(encoded);
            repository.save(sessionId, List.copyOf(queue));
            return true;
        }
    }

    List<String> contents(String sessionId) {
        synchronized (lockFor(sessionId)) {
            return inboxLocked(sessionId).stream().map(raw -> QueuedMessageCodec.decode(raw).content()).toList();
        }
    }

    List<RunStarter.QueuedMessage> messages(String sessionId) {
        synchronized (lockFor(sessionId)) {
            return entries(inboxLocked(sessionId));
        }
    }

    /** 版本核对、编辑与持久化在同一把会话锁内完成。 */
    boolean update(String sessionId, String revision, Predicate<ArrayList<String>> edit) {
        synchronized (lockFor(sessionId)) {
            Deque<String> queue = inboxLocked(sessionId);
            if (revision != null && !RunStarter.queueRevision(entries(queue)).equals(revision)) {
                return false;
            }
            ArrayList<String> items = new ArrayList<>(queue);
            if (!edit.test(items)) {
                return false;
            }
            queue.clear();
            queue.addAll(items);
            repository.save(sessionId, List.copyOf(queue));
            return true;
        }
    }

    void persist(String sessionId, Deque<String> queue) {
        synchronized (lockFor(sessionId)) {
            repository.save(sessionId, List.copyOf(queue));
        }
    }

    void clear(String sessionId) {
        synchronized (lockFor(sessionId)) {
            Deque<String> existing = inboxes.get(sessionId);
            if (existing != null) {
                existing.clear();
            }
            repository.save(sessionId, List.of());
        }
    }

    boolean hasSteering(String sessionId) {
        synchronized (lockFor(sessionId)) {
            return !repository.load("steer:" + sessionId).isEmpty();
        }
    }

    List<String> steering(String sessionId) {
        synchronized (lockFor(sessionId)) {
            return repository.load("steer:" + sessionId);
        }
    }

    void appendSteering(String sessionId, String encoded) {
        synchronized (lockFor(sessionId)) {
            ArrayList<String> pending = new ArrayList<>(repository.load("steer:" + sessionId));
            pending.add(encoded);
            repository.save("steer:" + sessionId, pending);
        }
    }

    String pollSteeringRaw(String sessionId) {
        synchronized (lockFor(sessionId)) {
            List<String> pending = repository.load("steer:" + sessionId);
            if (pending.isEmpty()) {
                return null;
            }
            String first = pending.getFirst();
            repository.save("steer:" + sessionId, pending.subList(1, pending.size()));
            return first;
        }
    }

    void clearSteering(String sessionId) {
        synchronized (lockFor(sessionId)) {
            repository.save("steer:" + sessionId, List.of());
        }
    }

    void saveAll(String sessionId, List<String> remainingQueue, List<String> steeringItems) {
        synchronized (lockFor(sessionId)) {
            repository.saveAll(Map.of(sessionId, remainingQueue, "steer:" + sessionId, steeringItems));
        }
    }

    boolean held(String sessionId) {
        synchronized (lockFor(sessionId)) {
            return repository.held(sessionId);
        }
    }

    void setHeld(String sessionId, boolean held) {
        synchronized (lockFor(sessionId)) {
            repository.setHeld(sessionId, held);
        }
    }

    void clearHold(String sessionId) {
        synchronized (lockFor(sessionId)) {
            repository.clearHold(sessionId);
        }
    }

    void forget(String sessionId) {
        synchronized (lockFor(sessionId)) {
            inboxes.remove(sessionId);
        }
    }

    private static List<RunStarter.QueuedMessage> entries(Deque<String> queue) {
        return queue.stream().map(QueuedMessageCodec::decode).toList();
    }
}
