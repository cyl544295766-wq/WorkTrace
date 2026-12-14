package com.worktrace.task.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.worktrace.common.api.Result;
import com.worktrace.common.exception.BizException;
import com.worktrace.task.TaskScope;
import com.worktrace.task.dto.TaskCompletionVO;
import com.worktrace.task.dto.TaskCreateReq;
import com.worktrace.task.dto.TaskPageReq;
import com.worktrace.task.dto.TaskScrollPage;
import com.worktrace.task.dto.TaskScrollReq;
import com.worktrace.task.dto.TaskUpdateReq;
import com.worktrace.task.entity.BizTask;
import com.worktrace.task.entity.BizTaskLog;
import com.worktrace.task.mapper.BizTaskLogMapper;
import com.worktrace.task.mapper.BizTaskMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 任务业务逻辑。
 *
 * <p>核心约束：所有读写都以 <b>user_id（登录会话用户）</b> 为过滤条件 —— 增删改查均带
 * {@code .eq(BizTask::getUserId, userId)}，多账号数据互不可见，且不写死任何 userId。
 *
 * <p>任务范围（task_scope）：查询按范围过滤；子任务创建时强制继承父任务范围；
 * 普通更新不改范围（传入不同值 400）；范围变更只能整棵子树迁移（事务保证一致）。
 * 范围只是当前用户内部的分组，user_id 隔离不变。
 *
 * <p><b>并发一致性</b>：新增子任务 / 整树迁移 / 级联删除都会改变任务树结构，三者统一经
 * {@link TaskTreeLocks} 在事务内先锁「起点所在树的顶层任务行」再做锁内复核——
 * 同一棵树的结构写操作完全串行，杜绝「读父范围 → 父被迁移/删除 → 再写子任务」的竞态。
 * 三条路径的事务都显式 {@code isolation = READ_COMMITTED}：RC 下范围锁定读不加间隙锁
 * （后代收集的锁不会泄漏并卡住无关任务树的 INSERT），且普通读逐语句当前读
 * （不存在 RR 快照过期）。普通字段更新不改结构与范围，无需抢锁。
 * 详见 TaskTreeLocks 类注释。
 */
@Service
public class TaskService {

    /** 状态/优先级默认值 */
    private static final int DEFAULT_STATUS = 0;   // 待办
    private static final int DEFAULT_PRIORITY = 2; // 中

    private final BizTaskMapper bizTaskMapper;
    private final BizTaskLogMapper bizTaskLogMapper;
    private final TaskTreeLocks taskTreeLocks;

    public TaskService(BizTaskMapper bizTaskMapper, BizTaskLogMapper bizTaskLogMapper,
                       TaskTreeLocks taskTreeLocks) {
        this.bizTaskMapper = bizTaskMapper;
        this.bizTaskLogMapper = bizTaskLogMapper;
        this.taskTreeLocks = taskTreeLocks;
    }

    /** 默认分类（前端未传时） */
    private static final String DEFAULT_CATEGORY = "OTHER";

    /**
     * 新增任务，归属会话用户；parentId 非空时校验父任务归属与范围，非法则 400。
     *
     * <p>并发安全：子任务路径先 {@link TaskTreeLocks#lockTree} 锁住父任务所在整棵树，
     * 在锁内读取父范围再 INSERT——与整树迁移、删父互斥，不存在「读到旧范围/父已删再插入」
     * 的窗口；校验与插入同事务，失败整体回滚。
     *
     * <p>RC 隔离（范围扫描无间隙锁、普通读逐语句当前读）；INSERT 也包进
     * {@link TaskTreeLocks#guard}——撞锁超时/死锁返回 429 而不是通用 500，且回滚不留残留。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BizTask create(Long userId, TaskCreateReq req) {
        // 会话级行锁等待上限：顶层新增不走 lockTree，但 INSERT 同样可能在锁上等待
        taskTreeLocks.prepareSession();
        BizTask task = new BizTask();
        task.setUserId(userId);
        task.setTitle(req.title());
        task.setContent(req.content());
        task.setStatus(req.status() == null ? DEFAULT_STATUS : req.status());
        task.setPriority(req.priority() == null ? DEFAULT_PRIORITY : req.priority());
        // 进度默认 0；直接建成已完成 → 100（与 update 的状态联动规则一致）
        task.setProgress(req.status() != null && req.status() == 2
                ? 100 : (req.progress() == null ? 0 : req.progress()));
        task.setPlanDate(req.planDate());
        task.setActualHours(req.actualHours());
        task.setCategory(req.category() == null || req.category().isBlank()
                ? DEFAULT_CATEGORY : req.category());
        task.setIsKey(req.isKey() == null ? 0 : req.isKey()); // 重点标记，默认普通

        // 层级：父任务必须存在且属于当前用户（防把子任务挂到别人名下）；
        // 子任务强制继承父任务范围——显式传入不一致的范围一律 400，禁止跨范围挂接。
        List<BizTask> parentPath = List.of();
        if (req.parentId() != null) {
            // 锁住父任务所在整棵树后再读范围：与整树迁移/删父互斥，读到的父范围即最终值
            parentPath = taskTreeLocks.lockPath(userId, req.parentId());
            BizTask parent = parentPath.isEmpty() ? null : parentPath.get(0);
            if (parent == null) {
                throw new BizException(Result.BAD_REQUEST, "父任务不存在或无权操作");
            }
            String parentScope = normalizeScope(parent.getTaskScope());
            if (req.taskScope() != null && !req.taskScope().isBlank()
                    && !parentScope.equals(req.taskScope())) {
                throw new BizException(Result.BAD_REQUEST,
                        "子任务范围必须与父任务一致，不允许跨范围挂接父子任务");
            }
            task.setParentId(req.parentId());
            task.setTaskScope(parentScope); // 继承父任务范围（锁内读取，不会与迁移交错）
        } else {
            // 顶层任务：用请求范围，缺省 COMPANY（旧客户端不传也按公司任务处理）
            task.setTaskScope(TaskScope.normalize(req.taskScope()));
        }

        LocalDateTime now = LocalDateTime.now();
        task.setCreateTime(now);
        task.setUpdateTime(now);
        // A4：直接建成已完成 → 完成时间与本次创建使用同一统一时间值（进度已在上方强制 100）。
        // 其他状态（含只传 progress=100 而未指定状态）finishTime 保持 NULL，状态语义不变；
        // 首次转完成/重复保存/移出完成的时间派生仍只由 update 负责。
        if (task.getStatus() == 2) {
            task.setFinishTime(now);
        }

        // INSERT 也可能在锁上等待（间隙锁/死锁）：纳入统一翻译——1205/1213 → 429 明确提示，
        // 其余异常原样抛出；抛出后 @Transactional 整体回滚，不残留任务
        TaskTreeLocks.guard(() -> bizTaskMapper.insert(task));

        // B2：新增子任务与父状态派生同一事务——已完成父任务新增未完成子任务 → 父回退
        // （清完成时间、进度改子任务均值），逐级向上；失败整体回滚（不留「子建了父没回退」）。
        // 锁已在 lockTree(parentId) 时持有，锁内读到的父链即最终状态。
        if (req.parentId() != null) {
            Map<Long, BizTask> changes = new LinkedHashMap<>();
            deriveAncestors(userId, parentPath, now, changes);
            applyStateChanges(userId, changes, now);
        }
        return task;
    }

    /** 历史行 task_scope 可能为 null（迁移前数据），统一按 COMPANY 解释 */
    private static String normalizeScope(String scope) {
        return scope == null || scope.isBlank() ? TaskScope.DEFAULT : scope;
    }

    /**
     * 删除任务（仅本人）——<b>级联删除全部后代</b>（前端提示"及其子任务"）。
     * 按 parent_id 逐层收集后代 id，最后一并 DELETE；userId 过滤保证只删自己的。
     *
     * <p>并发安全：先锁住该任务所在整棵树再收集与删除——新增子任务在同一把锁上互斥，
     * 不存在「收集完后代才插入的新任务躲过 DELETE 变成孤儿」的窗口；
     * 任务与跟进记录同事务删除，<b>父状态派生同事务</b>（B2：删除最后一个未完成子任务 →
     * 父任务按真实剩余子任务完成；删光子任务 → 父保持原状不误判完成），失败整体回滚。
     * RC 隔离：后代收集的范围锁定读不加间隙锁，不会把锁泄漏到无关任务树。
     *
     * @return 受影响任务确认结果（供前端同步父状态）；null = 任务不存在或非本人
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskCompletionVO delete(Long userId, Long id) {
        List<BizTask> path = taskTreeLocks.lockPath(userId, id);
        BizTask target = path.isEmpty() ? null : path.get(0);
        if (target == null) {
            return null;
        }
        Long parentId = target.getParentId();
        // 锁内逐层收集后代（当前读，读到的是加锁时刻的整棵子树；Set 防脏数据成环导致死循环）
        Set<Long> ids = taskTreeLocks.collectSubtreeRows(userId, id, target).keySet();
        boolean removed = TaskTreeLocks.guard(() -> bizTaskMapper.delete(Wrappers.<BizTask>lambdaQuery()
                .eq(BizTask::getUserId, userId)
                .in(BizTask::getId, ids))) > 0;
        if (!removed) {
            return new TaskCompletionVO(id, null, 0, List.of());
        }
        // 级联删除任务的跟进记录（ids 已由 user_id 圈定，无需再过滤）
        TaskTreeLocks.guard(() -> bizTaskLogMapper.delete(Wrappers.<BizTaskLog>lambdaQuery()
                .in(BizTaskLog::getTaskId, ids)));

        // B2：父状态派生与删除同事务（仅按真实删除结果调整；删除失败不会走到这里）
        Map<Long, BizTask> changes = new LinkedHashMap<>();
        if (parentId != null) {
            LocalDateTime now = LocalDateTime.now();
            deriveAncestors(userId, path.subList(1, path.size()), now, changes);
            applyStateChanges(userId, changes, now);
        }
        return toVO(id, null, changes);
    }

    /** 按归属查单个任务（供跟进记录等模块校验"任务存在且属于当前用户"） */
    public BizTask getOwned(Long userId, Long id) {
        return bizTaskMapper.selectOne(wrapsOwned(userId).eq(BizTask::getId, id));
    }

    /**
     * 部分更新（仅本人）。DTO 为 null 的字段不写入（MP 按 NOT_NULL 生成 SET）——
     * 「未提交 = 保留原值」；明确清空走 {@code clearFields}（白名单 planDate/actualHours，
     * 由 {@link #applyClearFields} 生成 SET NULL；未知字段名或与值冲突一律 400）。
     *
     * <p>完成时间 finish_time 为派生字段：状态首次变为已完成(2)时打当前时间戳
     * （重复保存已完成不刷新）；移出已完成时清空。清空 null 须走 UpdateWrapper
     * 的 {@code set}（实体 null 字段会被 MP 的 NOT_NULL 策略忽略）。
     *
     * @return 更新后的任务；null = 任务不存在或非本人
     */
    /**
     * 部分更新（仅本人）。DTO 为 null 的字段不写入（MP 按 NOT_NULL 生成 SET）——
     * 「未提交 = 保留原值」；明确清空走 {@code clearFields}（白名单 planDate/actualHours，
     * 由 {@link #applyClearFields} 生成 SET NULL；未知字段名或与值冲突一律 400）。
     *
     * <p><b>B2 完成语义收口</b>：带 status 的更新在 {@link TaskTreeLocks#lockTree} 锁内判定迁移——
     * <ul>
     *   <li>非完成态 → 已完成：与完成接口<b>同一套级联规则</b>（整棵子树完成 + 祖先派生，
     *       防止普通更新绕过完成规则）；</li>
     *   <li>已完成 → 非完成态（下拉移出完成）：<b>只处理本节点</b>（请求的具体状态、
     *       清完成时间、进度修正）并向上回退祖先，<b>不重置后代</b>（保留手动状态语义）；</li>
     *   <li>无 2 参与的迁移（0↔1、2→2）与纯字段更新：保持原单行语义，不触发任务树写入。</li>
     * </ul>
     * 完成时间 finish_time 为派生字段：状态首次变为已完成(2)时打当前时间戳
     * （重复保存已完成不刷新）；移出已完成时清空。清空 null 须走 UpdateWrapper
     * 的 {@code set}（实体 null 字段会被 MP 的 NOT_NULL 策略忽略）。
     *
     * @return 更新后的任务；null = 任务不存在或非本人
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BizTask update(Long userId, TaskUpdateReq req) {
        BizTask old;
        List<BizTask> path = List.of();
        if (req.status() != null) {
            // 状态写入必须锁内读最新行：与完成/删除/迁移/并发状态写串行，防止旧读覆盖最新状态
            path = taskTreeLocks.lockPath(userId, req.id());
            old = path.isEmpty() ? null : path.get(0);
            if (old == null) {
                return null;
            }
        } else {
            old = bizTaskMapper.selectOne(wrapsOwned(userId).eq(BizTask::getId, req.id()));
            if (old == null) {
                return null;
            }
        }

        // 普通更新不改范围：未传 taskScope 保留原值（upd 不设该字段，MP NOT_NULL 策略不写入）；
        // 传入与原值不同的范围直接 400 —— 范围变更必须整棵子树迁移，防止个人任务被改回公司任务
        if (req.taskScope() != null && !req.taskScope().equals(normalizeScope(old.getTaskScope()))) {
            throw new BizException(Result.BAD_REQUEST,
                    "任务范围变更需整棵子树一起迁移，请使用范围迁移接口");
        }

        LocalDateTime now = LocalDateTime.now();
        boolean toDone = req.status() != null && req.status() == 2 && old.getStatus() != 2;
        boolean fromDone = req.status() != null && req.status() != 2 && old.getStatus() == 2;

        if (toDone) {
            // 勾选完成 / 拖满 100 / 下拉选已完成 → 与完成接口同一套级联（防绕过）
            applyOtherFields(userId, req, now);
            Map<Long, BizTask> subtree = taskTreeLocks.collectSubtreeRows(userId, req.id(), old);
            Map<Long, BizTask> changes = new LinkedHashMap<>();
            computeCascade(true, req.id(), subtree, changes, now);
            deriveAncestors(userId, path.subList(1, path.size()), now, changes);
            applyStateChanges(userId, changes, now);
            return bizTaskMapper.selectOne(wrapsOwned(userId).eq(BizTask::getId, req.id()));
        }
        if (fromDone) {
            // 下拉移出完成：只处理本节点 + 祖先回退；后代保持用户手动设置的现状
            applyOtherFields(userId, req, now);
            List<BizTask> directKids = bizTaskMapper.selectList(wrapsOwned(userId)
                    .eq(BizTask::getParentId, req.id()));
            for (BizTask kid : directKids) TaskTreeLocks.requireSameScope(old, kid);
            int progress;
            if (req.progress() != null) {
                progress = req.progress(); // 显式进度（如拖离 100）以请求为准
            } else if (old.getProgress() == 100) {
                // 进度与状态一致性：叶子恢复 0（与勾选取消一致）；父任务改子任务均值且封顶 99
                progress = directKids.isEmpty() ? 0
                        : Math.min(averageProgress(directKids), 99);
            } else {
                progress = old.getProgress();
            }
            Map<Long, BizTask> changes = new LinkedHashMap<>();
            changes.put(req.id(), stateChange(req.id(), req.status(), progress, null));
            deriveAncestors(userId, path.subList(1, path.size()), now, changes);
            applyStateChanges(userId, changes, now);
            return bizTaskMapper.selectOne(wrapsOwned(userId).eq(BizTask::getId, req.id()));
        }

        // ── 无 2 参与（纯字段 / 0↔1 / 2→2）：原单行语义，不触发任务树写入 ──
        BizTask upd = new BizTask();
        upd.setTitle(req.title());
        upd.setContent(req.content());
        upd.setStatus(req.status());
        upd.setPriority(req.priority());
        upd.setProgress(req.progress());
        upd.setPlanDate(req.planDate());
        upd.setActualHours(req.actualHours());
        if (req.category() != null && !req.category().isBlank()) {
            upd.setCategory(req.category());
        }
        upd.setIsKey(req.isKey()); // 重点标记：null=不修改（NOT_NULL 策略），0/1 都写入
        upd.setUpdateTime(now);

        // 完成时间派生：以请求后的最终状态为准；状态→已完成时进度强制 100（联动）
        int newStatus = req.status() != null ? req.status() : old.getStatus();
        if (newStatus == 2) {
            upd.setProgress(100); // 已完成保持/强制进度 100
        }
        LambdaUpdateWrapper<BizTask> wrapper = Wrappers.<BizTask>lambdaUpdate()
                .eq(BizTask::getUserId, userId)
                .eq(BizTask::getId, req.id());
        if (newStatus != 2 && old.getFinishTime() != null) {
            wrapper.set(BizTask::getFinishTime, null); // 非完成态残留完成时间 → 清空（异常清理）
        }
        applyClearFields(req, wrapper);

        int affected = bizTaskMapper.update(upd, wrapper);
        if (affected == 0) {
            return null;
        }
        return bizTaskMapper.selectOne(wrapsOwned(userId).eq(BizTask::getId, req.id()));
    }

    /* ══ B2：统一任务完成业务规则（首页 / 任务管理 / 批量 / 状态下拉 / 进度拖动共用） ══ */

    /**
     * 完成 / 取消完成（统一入口，PUT /api/tasks/{id}/completion）。
     *
     * <p>锁住整棵树后在事务内完成：{@code completed=true} 级联完成整棵子树并向上派生祖先；
     * {@code completed=false} 级联取消整棵子树（叶子恢复待办、父任务回退进行中）并向上回退祖先。
     * 状态、进度、完成时间全部由服务端按统一规则计算——前端不再逐条回写父子状态。
     *
     * <p>并发：与新增子任务 / 级联删除 / 范围迁移 / 状态更新同一把顶层行锁串行；
     * 任一写失败整个事务回滚（绝不出现「子完成父失败」半截状态）。
     * 重复对已完成任务执行完成 → 无变化行、不写库（不覆盖原 finishTime）。
     *
     * @throws BizException(404) 任务不存在或非本人
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskCompletionVO setCompletion(Long userId, Long id, boolean completed) {
        List<BizTask> path = taskTreeLocks.lockPath(userId, id);
        BizTask target = path.isEmpty() ? null : path.get(0);
        if (target == null) {
            throw new BizException(Result.NOT_FOUND, "任务不存在或无权操作");
        }
        LocalDateTime now = LocalDateTime.now();
        Map<Long, BizTask> subtree = taskTreeLocks.collectSubtreeRows(userId, id, target);
        Map<Long, BizTask> changes = new LinkedHashMap<>();
        computeCascade(completed, id, subtree, changes, now);
        deriveAncestors(userId, path.subList(1, path.size()), now, changes);
        applyStateChanges(userId, changes, now);
        return toVO(id, completed, changes);
    }

    /**
     * 子树级联计算（锁内）：只把<b>真正变化</b>的行放进 changes。
     * <ul>
     *   <li>完成：子树内所有非完成行 → status=2、progress=100、finishTime=now（同一业务时间）；
     *       已完成行原样保留（重复完成不覆盖 finishTime）；</li>
     *   <li>取消：自底向上——叶子 → 待办(0) 且进度 100→0；非叶子父任务 → 进行中(1) 且
     *       进度改为子任务均值（未完成态封顶 99，消除 100%×未完成矛盾）；已完成行清 finishTime；
     *       本就未完成的行不动（不覆盖手动状态），但残留 finishTime 一并清掉。</li>
     * </ul>
     * 遍历按 BFS 深度自底向上（显式队列 + visited，无递归，深树不溢出）。
     */
    private void computeCascade(boolean completed, Long targetId, Map<Long, BizTask> subtree,
                                Map<Long, BizTask> changes, LocalDateTime now) {
        // 子树内父子分组（子任务必在子树内——子树=全部后代）
        Map<Long, List<BizTask>> childMap = new HashMap<>();
        for (BizTask row : subtree.values()) {
            if (row.getParentId() != null && subtree.containsKey(row.getParentId())) {
                childMap.computeIfAbsent(row.getParentId(), k -> new ArrayList<>()).add(row);
            }
        }
        // BFS 深度（自根=目标向下），排序按深度降序 → 自底向上处理
        Map<Long, Integer> depth = new HashMap<>();
        Deque<Long> queue = new ArrayDeque<>();
        depth.put(targetId, 0);
        queue.add(targetId);
        while (!queue.isEmpty()) {
            Long pid = queue.poll();
            for (BizTask child : childMap.getOrDefault(pid, List.of())) {
                if (depth.putIfAbsent(child.getId(), depth.get(pid) + 1) == null) {
                    queue.add(child.getId());
                }
            }
        }
        List<BizTask> ordered = new ArrayList<>(subtree.values());
        ordered.sort(Comparator.comparingInt((BizTask r) -> -depth.getOrDefault(r.getId(), -1)));

        for (BizTask row : ordered) {
            boolean hasKids = childMap.containsKey(row.getId());
            if (completed) {
                if (row.getStatus() != 2) {
                    changes.put(row.getId(), stateChange(row.getId(), 2, 100, now));
                }
                // 已完成：不动（finishTime 保留）
            } else if (row.getStatus() == 2) {
                int newStatus = hasKids ? 1 : 0; // 父回退进行中；叶子恢复待办（现有勾选取消语义）
                int newProgress;
                if (hasKids) {
                    newProgress = Math.min(averageProgressOf(childMap.get(row.getId()), changes), 99);
                } else {
                    newProgress = row.getProgress() == 100 ? 0 : row.getProgress();
                }
                changes.put(row.getId(), stateChange(row.getId(), newStatus, newProgress, null));
            } else if (row.getFinishTime() != null) {
                // 异常清理：非完成态不得残留完成时间
                changes.put(row.getId(), stateChange(row.getId(), row.getStatus(), row.getProgress(), null));
            }
        }
    }

    /**
     * 祖先逐级派生（锁内，底→顶）：有子任务且全部直接子任务完成 → 完成(2/100/首次打戳)；
     * 已完成但存在未完成子任务 → 回退进行中(1) + 清完成时间 + 进度改子任务均值(封顶99)；
     * 失去全部子任务（删光孩子）→ 保持原状（空集合不等于「全部完成」）；
     * 其余手动状态（待办/进行中/已延期且非全完成）不覆盖。
     *
     * <p>子任务取值优先用本事务已计算的 changes（同操作刚改过的行），保证逐级向上用最新结果。
     * 祖先行已由 {@link TaskTreeLocks#lockTree} 锁定；同树并发操作在顶层锚点互斥。
     */
    private void deriveAncestors(Long userId, List<BizTask> chain, LocalDateTime now,
                                 Map<Long, BizTask> changes) {
        List<Long> chainIds = chain.stream().map(BizTask::getId).toList();
        Map<Long, List<BizTask>> byParent = new HashMap<>();
        for (int i = 0; i < chainIds.size(); i += TaskTreeLocks.BATCH_SIZE) {
            List<Long> batch = chainIds.subList(i, Math.min(i + TaskTreeLocks.BATCH_SIZE, chainIds.size()));
            for (BizTask kid : bizTaskMapper.selectList(wrapsOwned(userId).in(BizTask::getParentId, batch))) {
                TaskTreeLocks.requireSameScope(chain.get(0), kid);
                byParent.computeIfAbsent(kid.getParentId(), k -> new ArrayList<>()).add(kid);
            }
        }
        for (BizTask anc : chain) { // 底→顶：父先于祖，逐级用最新值
            List<BizTask> children = byParent.getOrDefault(anc.getId(), List.of());
            if (children.isEmpty()) {
                continue; // 没有子任务：不因空集合自动完成（B2 七.3）
            }
            boolean allDone = true;
            for (BizTask c : children) {
                BizTask effective = changes.getOrDefault(c.getId(), c);
                if (effective.getStatus() != 2) {
                    allDone = false;
                    break;
                }
            }
            if (allDone && anc.getStatus() != 2) {
                changes.put(anc.getId(), stateChange(anc.getId(), 2, 100, now));
            } else if (!allDone && anc.getStatus() == 2) {
                int avg = averageProgressOf(children, changes);
                int progress = anc.getProgress() == 100 ? Math.min(avg, 99) : anc.getProgress();
                changes.put(anc.getId(), stateChange(anc.getId(), 1, progress, null));
            }
            // 其余：手动设置的待办/进行中/已延期保持原样
        }
    }

    /** 直接子任务进度均值（四舍五入；changes 中的行取本事务新值） */
    private static int averageProgressOf(List<BizTask> children, Map<Long, BizTask> changes) {
        long sum = 0;
        for (BizTask c : children) {
            BizTask effective = changes.getOrDefault(c.getId(), c);
            sum += effective.getProgress() == null ? 0 : effective.getProgress();
        }
        return (int) Math.round(sum / (double) children.size());
    }

    private static int averageProgress(List<BizTask> children) {
        long sum = 0;
        for (BizTask c : children) {
            sum += c.getProgress() == null ? 0 : c.getProgress();
        }
        return (int) Math.round(sum / (double) children.size());
    }

    /** 只承载待写状态的小载体（id + status/progress/finishTime），避免误写其他列 */
    private static BizTask stateChange(Long id, int status, int progress, LocalDateTime finishTime) {
        BizTask b = new BizTask();
        b.setId(id);
        b.setStatus(status);
        b.setProgress(progress);
        b.setFinishTime(finishTime); // null = 显式清空（走 wrapper.set）
        return b;
    }

    /** 落库：仅写变化行；finishTime 为 null 时用 UpdateWrapper#set 显式写 NULL（绕过 NOT_NULL 策略） */
    private void applyStateChanges(Long userId, Map<Long, BizTask> changes, LocalDateTime now) {
        record State(int status, int progress, LocalDateTime finishTime) {}
        Map<State, List<Long>> groups = new LinkedHashMap<>();
        for (BizTask c : changes.values()) {
            State state = new State(c.getStatus(), c.getProgress(), c.getFinishTime());
            groups.computeIfAbsent(state, k -> new ArrayList<>()).add(c.getId());
        }
        groups.forEach((state, ids) -> {
            for (int i = 0; i < ids.size(); i += TaskTreeLocks.BATCH_SIZE) {
                List<Long> batch = ids.subList(i, Math.min(i + TaskTreeLocks.BATCH_SIZE, ids.size()));
                BizTask upd = new BizTask();
                upd.setStatus(state.status());
                upd.setProgress(state.progress());
                upd.setUpdateTime(now);
                LambdaUpdateWrapper<BizTask> wrapper = Wrappers.<BizTask>lambdaUpdate()
                        .eq(BizTask::getUserId, userId).in(BizTask::getId, batch);
                if (state.finishTime() != null) upd.setFinishTime(state.finishTime());
                else wrapper.set(BizTask::getFinishTime, null);
                TaskTreeLocks.guard(() -> bizTaskMapper.update(upd, wrapper));
            }
        });
    }

    /** 完成类操作的非状态字段（标题/优先级/日期等 + clearFields）；无字段则跳过 */
    private void applyOtherFields(Long userId, TaskUpdateReq req, LocalDateTime now) {
        boolean any = req.title() != null || req.content() != null || req.priority() != null
                || req.planDate() != null || req.actualHours() != null || req.isKey() != null
                || (req.category() != null && !req.category().isBlank())
                || (req.clearFields() != null && !req.clearFields().isEmpty());
        if (!any) {
            return;
        }
        BizTask upd = new BizTask();
        upd.setTitle(req.title());
        upd.setContent(req.content());
        upd.setPriority(req.priority());
        upd.setPlanDate(req.planDate());
        upd.setActualHours(req.actualHours());
        if (req.category() != null && !req.category().isBlank()) {
            upd.setCategory(req.category());
        }
        upd.setIsKey(req.isKey());
        upd.setUpdateTime(now);
        LambdaUpdateWrapper<BizTask> wrapper = Wrappers.<BizTask>lambdaUpdate()
                .eq(BizTask::getUserId, userId)
                .eq(BizTask::getId, req.id());
        applyClearFields(req, wrapper);
        TaskTreeLocks.guard(() -> bizTaskMapper.update(upd, wrapper));
    }

    /** 变更集 → 确认结果（按 id 升序，稳定可断言） */
    private static TaskCompletionVO toVO(Long taskId, Boolean completed, Map<Long, BizTask> changes) {
        List<TaskCompletionVO.Affected> list = changes.values().stream()
                .sorted(Comparator.comparing(BizTask::getId))
                .map(c -> new TaskCompletionVO.Affected(
                        c.getId(), c.getStatus(), c.getProgress(), c.getFinishTime()))
                .toList();
        return new TaskCompletionVO(taskId, completed, list.size(), list);
    }

    /**
     * 明确清空：把 {@code clearFields} 声明的列写成 NULL（实体 null 会被 NOT_NULL 策略忽略，
     * 必须走 UpdateWrapper#set）。白名单外字段名、或同一字段既给值又要求清空 → 400，
     * 绝不静默忽略——否则前端会以为清掉了、回读却还在。
     */
    private static void applyClearFields(TaskUpdateReq req, LambdaUpdateWrapper<BizTask> wrapper) {
        if (req.clearFields() == null || req.clearFields().isEmpty()) {
            return;
        }
        for (String field : req.clearFields()) {
            switch (field) {
                case "planDate" -> {
                    if (req.planDate() != null) {
                        throw new BizException(Result.BAD_REQUEST,
                                "字段 planDate 同时提供了值与清空声明，语义冲突");
                    }
                    wrapper.set(BizTask::getPlanDate, null);
                }
                case "actualHours" -> {
                    if (req.actualHours() != null) {
                        throw new BizException(Result.BAD_REQUEST,
                                "字段 actualHours 同时提供了值与清空声明，语义冲突");
                    }
                    wrapper.set(BizTask::getActualHours, null);
                }
                default -> throw new BizException(Result.BAD_REQUEST,
                        "不支持清空的字段：" + field + "（仅支持 planDate、actualHours）");
            }
        }
    }

    /** 分页参数上限：页大小 500（与前端拉全量循环口径一致），页码 1-1000（防超大 OFFSET 扫描） */
    private static final int MAX_PAGE_SIZE = 500;
    private static final int MAX_PAGE_NUMBER = 1000;

    /**
     * 分页查询（仅本人 + 范围 + 状态/日期范围筛选）。
     * 非法页码/页大小一律钳制处理（不报错）：page 钳到 1-1000，size 钳到 1-500（≤0 回退默认 10），
     * 非数字参数由 Spring 类型转换统一 400；范围缺省 COMPANY、非法值 400。
     * 排序 create_time DESC, id DESC：id 决序保证同秒创建的任务跨页顺序稳定（offset 分页不重不漏的前提）。
     */
    public Page<BizTask> page(Long userId, TaskPageReq req) {
        int current = Math.min(Math.max(req.page(), 1), MAX_PAGE_NUMBER);
        int size = req.size() <= 0 ? 10 : Math.min(req.size(), MAX_PAGE_SIZE);
        Page<BizTask> page = new Page<>(current, size);

        LambdaQueryWrapper<BizTask> wrapper = wrapsOwned(userId)
                .eq(BizTask::getTaskScope, TaskScope.normalize(req.taskScope()))
                .eq(req.status() != null, BizTask::getStatus, req.status())
                .ge(req.startDate() != null, BizTask::getPlanDate, req.startDate())
                .le(req.endDate() != null, BizTask::getPlanDate, req.endDate())
                .orderByDesc(BizTask::getCreateTime)
                .orderByDesc(BizTask::getId);

        return bizTaskMapper.selectPage(page, wrapper);
    }

    /**
     * 游标分页（keyset）：排序固定 (create_time DESC, id DESC)，游标 = 上一页最后一条的
     * (create_time, id)，取 size+1 条判定 hasMore（末页不多发一次空请求）。
     *
     * <p>对比 offset 分页（/page，页码钳 1-1000）：keyset 没有页码上限——前端拉全量走这里，
     * 任务再多也不会因页码钳制被截断；且页间数据增删不会像 offset 那样造成窗口漂移
     * （删除只让行数变少，新增的任务排序键比游标新、不会重复交付）。
     * cursorTime 与 cursorId 必须同时出现或同时为空，半缺即 400（防止隐式从头翻页掩盖游标 bug）。
     */
    public TaskScrollPage scroll(Long userId, TaskScrollReq req) {
        int size = req.size() <= 0 ? MAX_PAGE_SIZE : Math.min(req.size(), MAX_PAGE_SIZE);
        boolean hasCursor = req.cursorTime() != null || req.cursorId() != null;
        if (hasCursor && (req.cursorTime() == null || req.cursorId() == null)) {
            throw new BizException(400, "分页游标参数不完整：cursorTime 与 cursorId 必须同时提供");
        }

        LambdaQueryWrapper<BizTask> wrapper = wrapsOwned(userId)
                .eq(BizTask::getTaskScope, TaskScope.normalize(req.taskScope()));
        if (hasCursor) {
            LocalDateTime t = req.cursorTime();
            Long cid = req.cursorId();
            // (create_time < 游标) OR (create_time = 游标 AND id < 游标id)——严格小于游标键，不重复交付
            wrapper.and(w -> w
                    .lt(BizTask::getCreateTime, t)
                    .or(n -> n.eq(BizTask::getCreateTime, t).lt(BizTask::getId, cid)));
        }
        wrapper.orderByDesc(BizTask::getCreateTime)
                .orderByDesc(BizTask::getId)
                .last("LIMIT " + (size + 1));
        List<BizTask> rows = bizTaskMapper.selectList(wrapper);

        boolean more = rows.size() > size;
        if (more) {
            rows = rows.subList(0, size);
        }
        BizTask last = more ? rows.get(rows.size() - 1) : null;
        return new TaskScrollPage(
                rows,
                more,
                last == null ? null : last.getCreateTime(),
                last == null ? null : last.getId());
    }

    /**
     * 整棵子树范围迁移：顶层任务及其全部后代一起改范围，子任务不能单独跨范围。
     *
     * <p>事务保证成功或失败一致（锁树 + 收集 + 单条 UPDATE 在同一事务内；UPDATE 单语句本身原子）。
     * userId 过滤贯穿收集与 UPDATE，跨用户 id 查不到也不会被改。
     *
     * <p>并发安全：先锁住该任务所在整棵树——与新增子任务、删父在同一把顶层锁上互斥。
     * 迁移期间不可能有新子任务插进收集结果之外；加锁后复核到的「子任务/已在此范围」
     * 都是锁内最新状态，幂等判断不会与另一次迁移交错。
     * RC 隔离：后代收集的范围锁定读不加间隙锁，持锁期间不会卡住无关任务树的新增。
     *
     * @param id          被迁移的顶层任务 id；直接传入子任务 id 返回 400
     * @param targetScope 目标范围（已校验合法）
     * @return 实际更新行数；已是目标范围返回 0（幂等）
     * @throws BizException(404) 任务不存在或非本人
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int migrateScope(Long userId, Long id, String targetScope) {
        // 目标范围校验放在最前：非法值在任何查询/写入之前 400（Controller @Pattern 之外的纵深防御）
        String scope = TaskScope.normalize(targetScope);
        BizTask target = taskTreeLocks.lockTree(userId, id);
        if (target == null) {
            throw new BizException(Result.NOT_FOUND, "任务不存在或无权操作");
        }
        if (target.getParentId() != null) {
            throw new BizException(Result.BAD_REQUEST,
                    "子任务不能单独调整范围，请迁移所属顶层任务及其全部子任务");
        }
        if (scope.equals(normalizeScope(target.getTaskScope()))) {
            return 0; // 已在目标范围：幂等 no-op（锁内读到的即最新范围）
        }

        // 锁内逐层收集整棵子树（当前读 + 预锁，与 delete 同一套逐层推进 + Set 防脏数据成环）
        Set<Long> ids = taskTreeLocks.collectSubtreeRows(userId, id, target).keySet();

        BizTask upd = new BizTask();
        upd.setTaskScope(scope);
        upd.setUpdateTime(LocalDateTime.now());
        return TaskTreeLocks.guard(() -> bizTaskMapper.update(upd, Wrappers.<BizTask>lambdaUpdate()
                .eq(BizTask::getUserId, userId)
                .in(BizTask::getId, ids)));
    }

    /** 归属过滤条件（user_id = 当前会话用户） */
    private LambdaQueryWrapper<BizTask> wrapsOwned(Long userId) {
        return Wrappers.<BizTask>lambdaQuery().eq(BizTask::getUserId, userId);
    }
}
