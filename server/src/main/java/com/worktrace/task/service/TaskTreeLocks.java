package com.worktrace.task.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.worktrace.common.api.Result;
import com.worktrace.common.exception.BizException;
import com.worktrace.task.entity.BizTask;
import com.worktrace.task.mapper.BizTaskMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import com.worktrace.task.TaskScope;
import java.util.Set;

/**
 * 任务树结构变更的<b>统一并发协调机制</b>（数据库行锁 + 锁内当前读复核）。
 *
 * <p><b>要解决的问题</b>：新增子任务、整树范围迁移、级联删除都是「先读父/整棵树、后写」的两步操作。
 * 两个请求交错时（读到父任务旧范围 → 父被迁移/删除 → 再写入子任务）会产生：
 * 父子任务范围不一致、跨用户父子关联、父被删后残留的孤儿任务。
 * 仅给方法加 {@code @Transactional} 只保证单请求原子、不互斥；前端禁用按钮挡不住多端并发；
 * 单机 Java 锁挡不住多实例部署——都不可靠。
 *
 * <p><b>方案</b>：所有会改变任务树结构的写操作（新增子任务 / 整树迁移 / 级联删除）必须在
 * <b>同一个 Spring 事务内</b>先调用 {@link #lockTree}，对「起点所在任务树的顶层任务行」加 X 行锁
 * （{@code SELECT ... FOR UPDATE}），之后整棵树的读与写全部在锁内完成：
 *
 * <ol>
 *   <li><b>锚点唯一</b>：顶层行是该树所有结构写操作的共同锚点——新增/迁移/删除对同一棵树完全串行。</li>
 *   <li><b>事务隔离 READ_COMMITTED（关键）</b>：三条路径的 {@code @Transactional} 都显式声明
 *       {@code isolation = READ_COMMITTED}，一举解决两个 RR 下的坑：
 *       ① RR 中 {@code parent_id} 非唯一索引上的范围锁定读会加 next-key/<b>间隙锁</b>，
 *       锁范围会盖到索引上相邻的、属于<b>无关任务树</b>的条目，把无关树的 INSERT 卡到超时
 *       （已实测复现）；RC 下锁定读与范围扫描<b>只锁读到的记录、不加间隙锁</b>，后代收集的锁
 *       不再泄漏到别的树，「不同任务树互不阻塞」才真正成立。
 *       ② RC 下普通读<b>每条语句都是当前读</b>（逐语句新建读视图），不存在 RR 一致性快照
 *       「锚点前建立、锁内读到旧数据」的过期问题——父链探测、锁内复核、后代收集读到的
 *       始终是最新已提交数据。</li>
 *   <li><b>稳定锁序，防死锁</b>：任意操作都「先抢顶层行，再按 id 升序锁定祖先路径与后代行」。
 *       同树操作在第一把锁即互斥；异树行集不相交；普通字段更新（{@code TaskService#update}）
 *       只锁单行且不等待其他锁——全系统不存在「A 等 B、B 等 A」的环。</li>
 *   <li><b>锁内复核</b>：加锁即复核——起点已消失 → 按各操作语义返回 400/404/false
 *       （这是并发下的正确结果，不是错误）；起点还在 → 父链必然齐全
 *       （parent_id 不可变、删除必整棵子树一起删），此刻读到的父范围就是最终值，
 *       据此写入绝不会与迁移/删除交错。锁内后代收集仍用锁定读（RC 下只锁本树记录），
 *       顺带为随后的整树 UPDATE/DELETE 预锁。</li>
 *   <li><b>明确失败，绝不静默</b>：行锁等待上限会话级压到 {@link #LOCK_WAIT_SECONDS} 秒
 *       （MySQL 默认 50s 会把前端挂死，见 {@link #prepareSession}）；等待超时（1205）或死锁（1213）
 *       统一翻译成 {@code BizException(429, "任务正在被其他操作修改，请稍后重试")}。
 *       该翻译由 {@link #guard} 统一负责，<b>所有可能在锁上等待的语句都必须包进去</b>
 *       （锁定读、后代收集、整树 UPDATE/DELETE、以及新增路径的 INSERT）——否则锁冲突会漏成
 *       通用 500。非锁冲突的异常（如唯一键冲突）不满足识别条件，原样抛出、语义不变。</li>
 * </ol>
 *
 * <p><b>使用约定</b>：{@link #lockTree} / {@link #collectSubtreeRows} 必须在
 * {@code @Transactional(isolation = READ_COMMITTED)} 方法内调用（行锁随事务提交/回滚自动释放，
 * 不存在手工释放漏掉的问题）；新方法若不走 {@link #lockTree}，也要先 {@link #prepareSession}
 * 再执行可能等待的语句，并把该语句包进 {@link #guard}。
 * 不改变结构与范围的普通字段更新无需抢锁——它与迁移靠行锁天然串行，写不出跨范围数据。
 * 未来任何新增的树结构写操作（如改父子关系）都必须走本类，否则并发保证失效。
 */
@Component
public class TaskTreeLocks {

    /** 行锁等待上限（秒）：超时 → 429 明确提示，不静默、不挂死前端 */
    public static final int LOCK_WAIT_SECONDS = 5;

    static final int BATCH_SIZE = 500;

    /** 并发冲突统一提示（1205 等待超时 / 1213 死锁都用它） */
    public static final String CONFLICT_MESSAGE = "任务正在被其他操作修改，请稍后重试";

    private final BizTaskMapper mapper;

    public TaskTreeLocks(BizTaskMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 会话准备：把当前连接的行锁等待上限压到 {@link #LOCK_WAIT_SECONDS} 秒。
     *
     * <p>每个结构写事务的第一件事（不走 {@link #lockTree} 的路径，如顶层新增的 INSERT，
     * 也必须先调它——否则 INSERT 在锁上要按 MySQL 默认 50s 才超时）。
     * SET SESSION 不参与锁、不会失败等待；连接池复用会保留该值，5s 对无锁等待请求无感。
     */
    public void prepareSession() {
        mapper.setLockWaitTimeout(LOCK_WAIT_SECONDS);
    }

    /**
     * 锁定 {@code startId} 所在的整棵任务树，返回起点的<b>最新锁定行</b>（当前读）。
     *
     * <p>顺序：会话级锁等待上限 → 沿父链普通读定位顶层（仅作提示）→ 锁顶层行 →
     * 按 id 升序锁定整条祖先路径并复核。父链探测中：起点不存在或非本人 → null；
     * 祖先行缺失/非本人（脏链）→ 停在最高可达节点作为锚点；成环 → 锚定环中 id 最小的节点
     * （从环内任一节点出发结果一致，保证所有操作抢同一把锁）。
     *
     * <p>返回 null 表示「起点已不存在或不属于该用户」——调用方按各自语义处理
     * （新增子任务 400 / 迁移 404 / 删除 false），这在并发下是正确结果。
     *
     * <p>前提：当前处于 {@code @Transactional(isolation = READ_COMMITTED)} 事务内，
     * 否则行锁随语句结束立即释放，且范围扫描会按 RR 加出泄漏到无关树的间隙锁。
     */
    public BizTask lockTree(Long userId, Long startId) {
        List<BizTask> path = lockPath(userId, startId);
        return path.isEmpty() ? null : path.get(0);
    }

    /** 锚点优先、路径按 id 锁定，返回从起点到根的当前行，供同事务祖先派生复用。 */
    List<BizTask> lockPath(Long userId, Long startId) {
        prepareSession();
        return guard(() -> {
            Hint hint = walkUp(userId, startId);
            if (hint == null) {
                return List.of();
            }
            // ① 先抢顶层（锚点）行锁：同树所有结构写操作在此互斥
            BizTask anchorRow = mapper.selectOne(Wrappers.<BizTask>lambdaQuery()
                    .eq(BizTask::getUserId, userId)
                    .eq(BizTask::getId, hint.anchorId())
                    .last("FOR UPDATE"));
            if (anchorRow == null) {
                // 顶层刚被并发删除：其删除必然连带起点（删除必整棵子树），起点不可能幸存
                return List.of();
            }
            if (hint.pathIds().size() == 1) {
                // 起点即锚点：上面这次锁定读就是起点的当前读
                return List.of(anchorRow);
            }
            // ② 再按 id 升序锁定整条祖先路径（当前读复核，锁序稳定）
            Map<Long, BizTask> rows = lockedRows(userId, hint.pathIds());
            if (!rows.containsKey(startId)) return List.of();
            if (rows.size() != hint.pathIds().size()) {
                throw new BizException(Result.BAD_REQUEST, "任务层级数据异常：祖先链不完整");
            }
            List<BizTask> path = hint.pathIds().stream().map(rows::get).toList();
            for (BizTask row : path) requireSameScope(anchorRow, row);
            return path;
        });
    }

    static void requireSameScope(BizTask parent, BizTask child) {
        if (!TaskScope.normalize(parent.getTaskScope()).equals(TaskScope.normalize(child.getTaskScope()))) {
            throw new BizException(Result.BAD_REQUEST, "任务层级数据异常：父子任务范围不一致");
        }
    }

    private Map<Long, BizTask> lockedRows(Long userId, List<Long> ids) {
        List<Long> sorted = ids.stream().sorted().toList();
        Map<Long, BizTask> rows = new LinkedHashMap<>();
        for (int i = 0; i < sorted.size(); i += BATCH_SIZE) {
            List<Long> batch = sorted.subList(i, Math.min(i + BATCH_SIZE, sorted.size()));
            for (BizTask row : mapper.selectList(Wrappers.<BizTask>lambdaQuery()
                    .eq(BizTask::getUserId, userId).in(BizTask::getId, batch)
                    .orderByAsc(BizTask::getId).last("FOR UPDATE"))) {
                rows.put(row.getId(), row);
            }
        }
        return rows;
    }

    // 深树才读当前用户的轻量边索引。仅用于定位，状态与范围始终取自锁内当前读。
    private List<BizTask> edges(Long userId) {
        return mapper.selectList(Wrappers.<BizTask>lambdaQuery()
                .select(BizTask::getId, BizTask::getParentId).eq(BizTask::getUserId, userId));
    }

    /** 锁内按层收集，深树转为内存遍历 + 分批锁定，避免每一层都要往返数据库。 */
    public Map<Long, BizTask> collectSubtreeRows(Long userId, Long fromId, BizTask startRow) {
        return guard(() -> {
            Map<Long, BizTask> rows = new LinkedHashMap<>();
            rows.put(fromId, startRow);
            List<Long> frontier = List.of(fromId);
            for (int level = 0; level < 3 && !frontier.isEmpty(); level++) {
                List<Long> next = new ArrayList<>();
                for (int i = 0; i < frontier.size(); i += BATCH_SIZE) {
                    List<Long> batch = frontier.subList(i, Math.min(i + BATCH_SIZE, frontier.size()));
                    for (BizTask child : mapper.selectList(Wrappers.<BizTask>lambdaQuery()
                            .eq(BizTask::getUserId, userId).in(BizTask::getParentId, batch)
                            .orderByAsc(BizTask::getId).last("FOR UPDATE"))) {
                        requireSameScope(startRow, child);
                        if (rows.putIfAbsent(child.getId(), child) == null) next.add(child.getId());
                    }
                }
                frontier = next;
            }
            if (!frontier.isEmpty()) {
                Map<Long, List<Long>> children = new HashMap<>();
                for (BizTask edge : edges(userId)) {
                    children.computeIfAbsent(edge.getParentId(), k -> new ArrayList<>()).add(edge.getId());
                }
                Deque<Long> queue = new ArrayDeque<>(frontier);
                Set<Long> remaining = new HashSet<>();
                while (!queue.isEmpty()) {
                    for (Long id : children.getOrDefault(queue.remove(), List.of())) {
                        if (!rows.containsKey(id) && remaining.add(id)) queue.add(id);
                    }
                }
                Map<Long, BizTask> deep = lockedRows(userId, new ArrayList<>(remaining));
                if (deep.size() != remaining.size()) throw new BizException(429, CONFLICT_MESSAGE);
                for (BizTask child : deep.values()) requireSameScope(startRow, child);
                rows.putAll(deep);
            }
            return rows;
        });
    }

    /**
     * 并发失败翻译：行锁等待超时（1205）/ 死锁（1213）→ 429 明确提示；其余异常原样抛出。
     *
     * <p>必须包住<b>所有</b>可能在锁上等待的语句：锚点/路径锁定读、后代收集、整树 UPDATE/DELETE，
     * 以及新增路径的 INSERT（INSERT 也可能撞上间隙锁/死锁）。漏包任何一处，锁冲突就会以
     * {@code CannotAcquireLockException} 冒到全局兜底、返回通用 500——语义错误且不可重试提示。
     *
     * <p>非锁冲突异常（唯一键冲突、语法错误等）不满足识别条件，原样抛出，不被包装成 429。
     */
    public static <T> T guard(SqlWork<T> work) {
        try {
            return work.get();
        } catch (DataAccessException e) {
            if (isLockContention(e)) {
                throw new BizException(429, CONFLICT_MESSAGE);
            }
            throw e;
        }
    }

    /** 可能在锁上等待的 SQL 工作单元 */
    @FunctionalInterface
    public interface SqlWork<T> {
        T get();
    }

    /** 沿父链向上探测，返回自底向上的路径 id 与应锁定的锚点 id；null = 起点不存在或非本人 */
    private Hint walkUp(Long userId, Long startId) {
        List<Long> path = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        Long cur = startId;
        Map<Long, BizTask> index = null;
        while (true) {
            if (path.size() == 3) {
                index = new HashMap<>();
                for (BizTask edge : edges(userId)) index.put(edge.getId(), edge);
            }
            BizTask row = index == null ? mapper.selectOne(Wrappers.<BizTask>lambdaQuery()
                    .eq(BizTask::getUserId, userId).eq(BizTask::getId, cur)) : index.get(cur);
            if (row == null) {
                if (path.isEmpty()) {
                    return null; // 起点不存在或非本人
                }
                // 祖先行缺失/非本人（脏链）：停在最高可达节点作为锚点（同一连通分量结果一致）
                return new Hint(path, path.get(path.size() - 1));
            }
            if (path.isEmpty() && !row.getId().equals(startId)) {
                return null; // 防御：读到的行与请求 id 不符，按不存在处理
            }
            if (!seen.add(row.getId())) {
                // 成环：锚定环中 id 最小的节点——从环内/环外任一节点出发都得到同一锚点
                int idx = path.indexOf(row.getId());
                List<Long> cycle = path.subList(idx < 0 ? 0 : idx, path.size());
                return new Hint(path, Collections.min(cycle));
            }
            path.add(row.getId());
            if (row.getParentId() == null) {
                return new Hint(path, row.getId()); // 到顶：顶层任务即锚点
            }
            cur = row.getParentId();
        }
    }

    /** 父链探测结果：自底向上的路径 id + 应加锁的锚点 id */
    private record Hint(List<Long> pathIds, Long anchorId) {
    }

    /** 是否为行锁等待超时/死锁（沿 cause 链找 SQLException 错误码，兜底按异常类名识别） */
    private static boolean isLockContention(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < 20; depth++) {
            if (t instanceof SQLException sql) {
                int code = sql.getErrorCode();
                if (code == 1205 || code == 1213) {
                    return true;
                }
            }
            String name = t.getClass().getSimpleName();
            if (name.contains("Deadlock") || name.contains("LockWait")
                    || name.contains("CannotAcquireLock")) {
                return true;
            }
            Throwable next = t.getCause();
            if (next == t) {
                break;
            }
            t = next;
        }
        return false;
    }
}
