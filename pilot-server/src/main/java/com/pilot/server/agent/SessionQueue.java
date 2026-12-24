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
 * 同一会话的普通排队和本轮补充各存一份，共用一把锁。清空后再次访问仍能找到原来那把锁。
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

    /** 同一个会话固定用同一把锁，不必为每个访问过的会话长期留一个锁对象。 */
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

    /** 在锁内取得当前队列再交给调用方处理，中间不能插入另一轮修改。 */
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

    /** 只看文本的入口不需要附件，编辑队列则要用下面的完整消息。 */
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
            // 下标还是那个下标，内容可能已被别人换过，先核对用户操作时看到的版本。
            if (revision != null && !RunStarter.queueRevision(entries(queue)).equals(revision)) {
                return false;
            }
            // 在副本上试着改，编辑被拒绝时原队列保持不动。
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

    /** 连同保存过的队列一起清掉，免得重启后已删消息又跑起来。 */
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

    /** 当前轮要立即处理的补充单独存，不能排到下一轮消息后面。 */
    void appendSteering(String sessionId, String encoded) {
        synchronized (lockFor(sessionId)) {
            String key = steeringKey(sessionId);
            ArrayList<String> pending = new ArrayList<>(repository.load(key));
            pending.add(encoded);
            repository.save(key, pending);
        }
    }

    /** 取走最早的一条补充并保存余下的，避免下一次轮询又读到同一条。 */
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

    /** 用户把队首消息转成即时补充时，两边列表得一起保存。 */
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

    /** 这里只丢弃内存里的队列，是否清空保存过的消息由调用方决定。 */
    void forget(String sessionId) {
        synchronized (lockFor(sessionId)) {
            inboxes.remove(sessionId);
        }
    }

    private static List<RunStarter.QueuedMessage> entries(Deque<String> queue) {
        return queue.stream().map(QueuedMessageCodec::decode).toList();
    }
}
