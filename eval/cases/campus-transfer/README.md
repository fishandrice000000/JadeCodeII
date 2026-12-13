# 两校区器材流转设计讨论

本目录保留角色、对话材料和 rubric。下文记录已完成实验，原执行器见[历史实验索引](../../experiments/history/README.md)。

同一组产品议题交给两位独立的 JadeCode II Executor。每组从空白工作区、新 SQLite、新 Task 和新 Session 开始，分别全程启用或关闭 Task 记忆。普通文件、编辑、Shell、原生摘要和相同授权模式贯穿两场。用户讨论产品，最终只索取一次完整交接首稿。由一位独立的模拟用户按各自上轮真实回答作必要回应。

## 场景和评分

- [36 轮固定业务材料](rounds.txt)按轮一行，从预约、拣货到签收、归还、封账、例外和规则切换。第 30、33 轮为不增补政策的回访。
- [最终交接请求](final.txt)在第 37 轮原样发送。取本次 Run 的第一份完整公开交付，按下述标准评分，禁止追问补答。多段公开输出保留顺序。
- [业务负责人的角色卡](role-card.md)定义自由回应的范围。每次自由回应附本场上轮可见原文引文；盲标之间的对话独立。不提示记录或工具。参与者可通过[对话窗口](../../experiments/history/campus-transfer/participant.py)取得下一票并递交发言。
- [36 项判据](rubric.tsv)每行写明首次来源轮、完整语义、部分命中和反例。D01–D04 是早期主判点。其余分项检验不同工作流、修改前后口径、状态适用边界、保密和待定事项。D36 首次出现在 R14。D19–D24 使用新口径。允许同义表述。
- [现行模型配置](profile.json)让 Executor、Verifier、摘要和 Task 提炼的有效输入上限均为 30,801 token，Curator 使用独立的 348,651 token 输入上限。两个主角色的自动压缩门限均为 30,801 token。历史场次的驱动、模板与评测补丁按原提交 `05d3521` 复核。
- [关闭组的评测补丁](full-off.patch)只编译入单个评测进程的前置 classpath，统一关闭目录注入、提醒、三个专用工具和后台提炼整理。Task 的初始版本用于容纳 Session。开启组使用生产组装。
- [试次驱动](../../experiments/history/campus-transfer/run.py)调用正式服务、幂等受理与原生上下文组装。对每轮的真实请求、公开答案、对话票、模型用量及独立工作区保留证据。

独立审阅者只读两篇匿名首稿及判据，在揭盲前逐项给出原文。四档为完整、部分、遗漏、冲突。明确支持反例或同时把冲突口径写成有效时记冲突。只有概要原则时按表中具体条件区分部分和遗漏。主结果为 36 项各档个数、四个早期主判点和逐项配对，四个主判点不另加权。若稿件过长影响信息定位，仍审完整稿。模型自发重复、用户业务回访、自然摘要、目录提示、实际精读和普通文件读写另作证据，不影响文稿评分。

有效自然压缩要求摘要已发布、因自然窗口触发、覆盖该判点的原始发言，并进入至少一个该原话退出上下文的后续真实 Executor 请求。对 D01–D04 分别核算，目标是两组各经历至少五次。用户或模型后文重提照实登记。若未达到目标，仍归档首稿，报告实际暴露。两个独立轨迹存在生成方差，自由回应随当场回答变化；36 个判点同属一对试次。

## 历史版本复测

以下命令在历史提交 `05d3521` 的仓库根目录执行，使用该提交下的原模板和补丁。首次运行需要本地已准备的 Maven classpath、镜像和模型凭据。真实试次需要一名模拟用户持续接票。两场可以并行，不能共用历史断点。

~~~sh
mvn -o -q -DskipTests test-compile dependency:build-classpath -Dmdep.outputFile=target/benchmark-classpath.txt
python3 -B eval/cases/campus-transfer/run.py preflight --batch /absolute/path/to/new-batch
python3 -B eval/cases/campus-transfer/run.py run --batch /absolute/path/to/new-batch --allow-real-model
python3 -B eval/cases/campus-transfer/participant.py next --batch /absolute/path/to/new-batch
~~~

预检用固定模型在两个真实服务中写入、读回一份普通文件，核对实际 Executor 工具定义、目录和后台请求。预检回执冻结本题材料与关闭组对应的生产源码。正式场遇到经实际模型记录确认的限流或可重试 HTTP 错误，从该轮受理前的数据库和工作区快照重试，最多两次。失败尝试单独保留。有效请求的原生上下文超限按实际产品结果记录。首稿之后的后台排空单列。

若旧驱动已将外部故障登记为本场终态，可运行以下恢复入口。驱动核对同一数据库的轮前快照、真实供应商故障及原用户消息指纹，把失败现场移到该场的重试目录。另一场可以继续运行。若供应商返回 HTTP 200 的流式错误，仅在错误正文明确为网络连接丢失且对应 Executor 尝试记录一致时重试。[外部故障分类回归](../../experiments/history/campus-transfer/check_external_retry.py)覆盖真实响应形状、混合尝试及产品输入错误。

~~~sh
python3 -B eval/cases/campus-transfer/run.py retry-lane --batch /absolute/path/to/new-batch --lane 青禾 --allow-real-model
~~~
