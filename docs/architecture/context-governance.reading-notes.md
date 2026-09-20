# 图解读笔记 · context-governance.html

- **范围**：hi-ox-service 自研 Agent Harness 的上下文与工作记忆治理机制（as-built，commit `e7c96e6`）。
- **受众语言**：工程/架构；节点保留类名与方法名以便回溯代码。

## 每张图回答什么
1. **图①生命周期**：治理「在哪介入」——每次 `callModel` 前必经 `ContextManager.prepare()`；工具结果在回灌前 `externalize`。
2. **图②压缩阶梯**：如何「收敛且不越界」——破坏性从小到大逐级施压，达标即停；绿框「系统前缀+当前问题不可变 / 工具严格配对」是公共闸门。
3. **图③超限闭环**：超限后如何「稳定恢复」——不切换、不计熔断、已产出不重试；限次逐次收紧预算。
4. **图④数据拓扑**：外置正文与会话原文/滚动摘要是**独立通道**，外置过期不影响事实源。

## 阅读要点 / 陷阱
- 阶梯顺序 ≠ 固定执行：`fits()` 一旦达标即 `break`，靠前的无损策略先被消耗。
- `emergency` 关口只在策略链整体未达标时兜底，且「只有更小才采纳」，不会反向增大。
- 红色虚线回环只在**未产出任何事件**时成立；有产出改走「部分文本 + 安抚」，不在此环内。
- 工具外置的 `read_tool_result` 回读页被刻意排除在 snip 之外，避免翻页跳过正文。

## 假设与置信度
- 全部节点置信度 **high**（代码直读）；`estimateMultiplier`/校准属运行时自适应，非静态保证。
- 多副本共享外置存储为**规划分支**（端口就绪、实现缺位），图中以约束说明呈现，不画成已落地。

## 证据锚点（节选）
| 结论 | 位置 |
| --- | --- |
| 每请求治理关口 | `ContextManager.java:65-128` · `TurnEngine.java:348-366` |
| 保护+配对闸门 | `ContextManager.prepare:96-99,116-121` · `validate:212-225` |
| 阶梯定义 | `ContextCompactors.defaults():14-16` |
| 超限分类/不切换不计熔断 | `ProviderFailure.isContextOverflow` · `FailoverChain.onError:126-152` |
| 外置+分页回读 | `ContextManager.externalize:141-170` · `ReadToolResultTool.java` |
| 淘汰轮→滚动摘要 | `ContextManager.rememberEvicted:172-178` |
| 装配与配置 | `ContextConfiguration.java` · `ContextProperties.java` |
