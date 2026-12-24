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

import com.pilot.kit.util.Checks;
import com.pilot.server.run.RunStarter;
import com.pilot.server.store.QueuedMessageRepository;

/**
 * 会话级消息队列：封装普通排队消息、引导消息、暂停状态与分段会话锁，确保并发 forget 后仍命中同一把稳定锁。
 */
class SessionQueue {

    private static final int LOCK_STRIPES = 256; // 稳定分段锁槽位数
    private static final String STEERING_KEY_PREFIX = "steer:"; // 引导消息存储键前缀

    private final Object[] locks = IntStream.range(0, LOCK_STRIPES).mapToObj(i -> new Object()).toArray(); // 会话分段锁数组
    private final ConcurrentMap<String, Deque<String>> inboxes = new ConcurrentHashMap<>(); // 会话排队消息内存缓存
    private final QueuedMessageRepository repository; // 排队与引导消息持久化仓储
    private final Predicate<String> hasActiveRun; // 判断会话是否存在活动运行

    SessionQueue(QueuedMessageRepository repository, Predicate<String> hasActiveRun) {
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.hasActiveRun = Checks.isNotNull(hasActiveRun, "hasActiveRun 不能为空");
    }

    private Object lockFor(String sessionId) {
        int hash = sessionId == null ? 0 : sessionId.hashCode() & Integer.MAX_VALUE;
        return locks[hash % locks.length];
    }

    private static String steeringKey(String sessionId) {
        return STEERING_KEY_PREFIX + sessionId;
    }

    // 仅在持有当前会话分段锁时调用
    private Deque<String> inboxLocked(String sessionId) {
        return inboxes.computeIfAbsent(sessionId, key -> new ArrayDeque<>(repository.load(key)));
    }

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

    // 只有存在活动运行时才入队，检查与入队在同一把会话锁内完成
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

    // 版本核对、编辑与持久化在同一把会话锁内原子完成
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
            return !repository.load(steeringKey(sessionId)).isEmpty();
        }
    }

    List<String> steering(String sessionId) {
        synchronized (lockFor(sessionId)) {
            return repository.load(steeringKey(sessionId));
        }
    }

    void appendSteering(String sessionId, String encoded) {
        synchronized (lockFor(sessionId)) {
            String key = steeringKey(sessionId);
            ArrayList<String> pending = new ArrayList<>(repository.load(key));
            pending.add(encoded);
            repository.save(key, pending);
        }
    }

    String pollSteeringRaw(String sessionId) {
        synchronized (lockFor(sessionId)) {
            String key = steeringKey(sessionId);
            List<String> pending = repository.load(key);
            if (pending.isEmpty()) {
                return null;
            }
            String first = pending.getFirst();
            repository.save(key, pending.subList(1, pending.size()));
            return first;
        }
    }

    void clearSteering(String sessionId) {
        synchronized (lockFor(sessionId)) {
            repository.save(steeringKey(sessionId), List.of());
        }
    }

    void saveAll(String sessionId, List<String> remainingQueue, List<String> steeringItems) {
        synchronized (lockFor(sessionId)) {
            repository.saveAll(Map.of(sessionId, remainingQueue, steeringKey(sessionId), steeringItems));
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
