





# P0 同源播放夹具

## 基线与边界

- 独立沙箱初始 HEAD：`c0d9ce0066e8dea62e21504ee1e9c7ebf72cc8b3`，与任务给定的远端 main 一致；初始工作树干净。以该提交为基线，未假设主任务的未提交内容可见。
- 可读的依据：[插件规范](../../../../docs/PLUGIN_SPEC.md)、[缓存规范](../../../../docs/CACHING.md)、[Rust CI 命令](../../../../.github/workflows/core.yml)、[JSON 示例](../../../../examples/plugins/json-site-template.json)与当前 Rust 导入器／解析器。仓库无 `knowledge-base/`，此沙箱无可读的连接知识文件或另行提供的 P1–P3 规范。启动时 Python 可用，Cargo/Rust 与 Java 不在 PATH；本任务安装了 Rust 主机测试工具。这里没有 Android 或端到端播放验证。
- 当前 schema 1 只接受 `home`、`search`、`detail`。当前标签／作者按来源执行普通搜索；专用端点不存在。`current/manifest.json` 是可离线验证的 manifest，导入后默认禁用且无域名授权。`candidate/` 和 `scenarios.json` 都是测试数据，不能当 manifest 导入。候选字段、请求种类与测试门名称都不定义生产协议。
- 只有一个虚构来源 `com.example.playback-fixture`。文档与媒体使用两种保留域名，便于分别模拟浏览与媒体授权；不连接这些域名。异源标记只是无效输入，不安装第二来源。

## 可复用输入

P1 从 [scenarios.json](scenarios.json) 按用例选择响应。路径相对此目录，`status` 默认 200。表中 key 是响应变体名；匹配实际请求时使用当前来源及 `kind`、`workId`／`anchorId` 或 `query`、`page`，同一次测试可为相同参数按调用序号指定不同变体。A/B 的工作 ID 来自 listing 与请求路径；当前解析器还会从媒体文件名派生 detail ID，不能拿该值或标题当作品引用。

| 作品 | 工作 ID | 标题 | 标签 | 作者 |
| --- | --- | --- | --- | --- |
| A | `work-a` | Amber Skies | Clouds | Ada Vale |
| B | `work-b` | Blue Tides | Oceans | Bo Reed |

P1 用实际导入所得的来源 ID 和 checksum 绑定 A 的上下文；不信任响应给出的来源 ID。候选正例的 `data.items[]` 只携带来源 ID、站内作品 ID 和展示标题，无授权信息或可播放地址。候选适配层只接受 A 所属来源的站内 ID；B 必须经同一来源详情路径打开。外部 URL、同主机 URL 和路径在这组夹具中均不是合法 ID。候选缺字段样本中的必需字段指该夹具约定的 `sourceId`、`id`、`title`。

## 场景与预期

| 输入 / 操作 | 预期 |
| --- | --- |
| `home` → `detail-a` / `detail-b` | 当前解析器留下两张卡；重复 ID 合并，缺必需字段的行丢弃。详情的标题、作者、标签与媒体路径能区分 A/B。 |
| `detail-a` → 点击同响应标签 → `legacy-search` | 当前解析器得到 “Blue Tides” 标题标签而非 B 引用；现有同源搜索用该标题得到 B。当前播放页在成功启动旧搜索后关闭播放目标；P3 按基线测旧按钮，独立推荐入口另行断言保持 A。 |
| A 播放时无点击；显式打开后选 `rec-a` | 打开前无独立推荐请求；打开后只发一个以 A 为锚点的推荐请求，A 继续播放，无自动详情或播放调用。 |
| `rec-empty` / `rec-failure` | 分别为空状态和请求失败；保持 A，不通过搜索或旧标签补齐。 |
| `rec-duplicate` / `rec-missing` / `rec-out-of-scope` | 重复 B 最多显示一次；缺字段或非法引用不显示、不触发详情或播放。 |
| 点击 B → `detail-b` → 返回 | 只加载 B 的资料；返回 A 的播放会话，保持身份与进度，不重建媒体请求。 |
| 在 B 资料页明确播放 | 未独立完成授权时保持 A；授权通过后才切 B。详情成功、返回、空／失败响应本身均不能切播。 |
| 标签 Oceans、作者 Bo Reed：专用端点已声明 | 分别走 `tag-specific` / `author-specific`；替换为对应 `*-empty` 或 `*-failure` 后仍不补发搜索。 |
| 标签／作者专用端点未声明 | 分别走 `tag-search` / `author-search`；若同源 search 也不可用，则无请求。专用端点路径为候选；当前 manifest 仅覆盖缺失后的搜索输入。 |

## P3 顺序控制与观察点

在测试替身拦截请求，给每个 `(kind, 参数, 调用序号)` 单独设等待与释放信号。请求开始后记录调用键；测试可选择释放成功响应、释放失败或取消。推荐、详情、搜索、播放授权与缓存提交分别控制，不共用延时或 FIFO。为了测试提交竞态，在响应已交还后、实际尝试写入前再设一道独立门。记录请求开始、响应交还、缓存提交／丢弃、UI 发布、授权结果和新建播放的事件；比较缓存快照及播放会话 ID。下列为 P3 应执行的顺序，不是 P0 运行结果：

| 检查 | 顺序与断言 |
| --- | --- |
| 旧响应晚到 | 挂起第 1 次 `rec-a`，关闭再打开；先释放第 2 次 `rec-empty`，再释放第 1 次。保持新空结果，旧 B 不发布。 |
| 撤权／提交 | 一次在 `rec-a` 响应返回前撤销当前浏览授权；另一次先交还响应再在提交门处撤权、放行。检查无结果发布、无新缓存写入、无后续详情／播放请求；独立验证旧快照不能绕过撤权。对 B 资料加载可同样挂起 `detail-b`。 |
| 播放授权 | 打开 B 资料后挂起 B 播放授权；在放行前撤销媒体授权，释放后不能创建 B 播放。独立运行授权允许的对照。 |
| 进程重建 | 分别在请求挂起时和已产生候选缓存后销毁原实例，用持久化状态创建新实例。无新手势时推荐请求、B 详情请求和 B 播放请求增量为零；迟到回调不进入新实例。重新手动打开才可重新请求。 |
| 当前入口预算／负向回归 | 清空夹具事件后计数：每次显式打开冷推荐增量 1 个推荐、0 个详情/搜索/新播放；点 B 增量最多 1 个详情、0 个新播放；返回不发请求。单独测旧标题搜索、标签／作者路由、拒绝记录。不把 A 的正常媒体续读算成新播放。这里的计数是夹具断言，P3 仍需用当前入口量测实际开销和负向回归。 |

## 本地复跑

从仓库根目录运行。首次需要取得 Cargo 锁定的依赖；已缓存后可离线运行。下列检查没有连接任何夹具来源或媒体地址。

| 实际命令 | 结果 |
| --- | --- |
| `cargo test --locked --manifest-path core/Cargo.toml --test playback_p0_fixtures --test example_plugins --test request_compatibility` | 13 项通过：夹具 2 项，现有示例 4 项，请求兼容性 7 项。 |
| `cargo test --locked --offline --manifest-path core/Cargo.toml` | 101 项通过，含上述用例。 |
| `cargo test --locked --offline --manifest-path core/Cargo.toml --features jni-bridge jni::tests::` | JNI 定向测试 1 项通过。 |
| `cargo fmt --manifest-path core/Cargo.toml --all -- --check` | 通过。 |
| `cargo clippy --locked --manifest-path core/Cargo.toml --all-targets --features jni-bridge -- -D warnings` | 通过。 |
| `python3 core/tests/fixtures/playback_p0/check_catalog.py` | 12 个 JSON 文档、18 条请求与响应文件映射通过结构检查。 |

当前 Rust 测试只执行支持的导入与解析。候选检查只验证夹具结构和路由引用，不验证产品对独立推荐、标签／作者专用端点或竞态的运行时行为。


