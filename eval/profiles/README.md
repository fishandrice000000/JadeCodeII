# 评测服务模板

这里的 JSON 提供 JadeCode II 的服务配置。Executor 和 Verifier 的输出上限分别填在 `execution.maxOutputTokens.executor` 和 `execution.maxOutputTokens.verifier`。摘要、Task 提炼和 Curator 各有独立的输出上限。

| 模板 | 用途 |
| --- | --- |
| [32K 摘要窗口](compaction-window-32k.json) | Executor 和 Verifier 的有效输入上限及压缩门限均为 30,801，Curator 输入上限为 348,651 |
| [128K 摘要窗口](compaction-window-128k.json) | Executor 和 Verifier 的配置输入上限及压缩门限均为 94,371 |
| [1M 摘要窗口](compaction-window-1m.json) | 比较全窗口下的上下文压缩行为 |
| [OpenCode Go 大窗口](opencode-go-deepseek-flash-high-wide.json) | 使用 DeepSeek 高思考档位的大窗口试次 |
| [OpenCode Go 大窗口 90 分钟](opencode-go-deepseek-flash-high-wide-90min.json) | 为长试次提高 Executor 和 Verifier 的回复额度 |
| [OpenCode Go 文件备份](opencode-go-file-backup-high.json) | 文件备份题使用的 DeepSeek 高思考档位配置 |

[离线预检](../../src/test/java/com/jadecode/app/CompactionProfileMain.java) 从测试类路径读取模板，输出 Executor、Verifier、摘要、Task 提炼和 Curator 的有效输入及输出上限。前两个用途同时显示自动压缩门限。预检无需模型凭据或启动正式服务。

返回[评测说明](../README.md)。
