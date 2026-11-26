package com.jadecode.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.Success;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 验收 JSON 脚本加载器的请求匹配、Curator 特殊匹配和漏配诊断。
 */
class ScriptedModelScriptTest {

    /** 测试临时目录。 */
    @TempDir
    Path folder;

    /**
     * 普通请求按请求 ID 和尝试号选择，Curator 按 Task ID 与 turn 选择。
     *
     * @throws Exception 脚本加载失败
     */
    @Test
    void matchesNormalRequestsAndCuratorByStablePosition() throws Exception {
        Path script = Files.writeString(folder.resolve("script.json"), """
                {
                  "requests": {
                    "mr-run-1-t1": [
                      {"reply": {"content": [{"type": "text", "text": "first"}]}},
                      {"reply": {"content": [{"type": "text", "text": "second"}]}}
                    ]
                  },
                  "curator": [
                    {"taskId": "task-1", "turn": 1, "attempts": [
                      {"reply": {"content": [{"type": "text", "text": "curate"}]}}
                    ]}
                  ]
                }
                """, StandardCharsets.UTF_8);
        ScriptedModelScript loaded = ScriptedModelScript.load(script);
        assertEquals("first", text(loaded.complete(request("mr-run-1-t1"), 1, update -> {
        })));
        assertEquals("second", text(loaded.complete(request("mr-run-1-t1"), 2, update -> {
        })));
        assertEquals("curate", text(loaded.complete(request("curation-task-1/curator-1-t1"), 1, update -> {
        })));
        assertEquals(64, loaded.digest().length());
    }

    /**
     * 漏配和尝试越界必须报告实际请求位置。
     *
     * @throws Exception 脚本加载失败
     */
    @Test
    void reportsActualPositionForMissingRequestOrAttempt() throws Exception {
        Path script = Files.writeString(folder.resolve("script.json"), """
                {"requests": {"mr-run-1-t1": [
                  {"reply": {"content": [{"type": "text", "text": "only"}]}}
                ]}}
                """, StandardCharsets.UTF_8);
        ScriptedModelScript loaded = ScriptedModelScript.load(script);
        Failure missing = assertInstanceOf(Failure.class,
                loaded.complete(request("mr-run-9-t3"), 1, update -> {
                }));
        assertEquals(FailureKind.INVALID_RESPONSE, missing.kind());
        assertFalse(missing.retryable());
        assertTrue(missing.message().contains("mr-run-9-t3"));
        assertTrue(missing.message().contains("turn=3"));
        assertTrue(missing.message().contains("attempt=1"));
        Failure exhausted = assertInstanceOf(Failure.class,
                loaded.complete(request("mr-run-1-t1"), 2, update -> {
                }));
        assertFalse(exhausted.retryable());
        assertTrue(exhausted.message().contains("attempt=2"));
        assertTrue(exhausted.message().contains("configured=1"));
    }

    /**
     * 同一 Curator 位置同时存在精确请求和 Curator 条目时拒绝歧义。
     *
     * @throws Exception 脚本加载失败
     */
    @Test
    void rejectsAmbiguousCurationMatch() throws Exception {
        Path script = Files.writeString(folder.resolve("script.json"), """
                {
                  "requests": {"curation-task-1/curator-1-t1": [
                    {"reply": {"content": [{"type": "text", "text": "exact"}]}}
                  ]},
                  "curator": [
                    {"taskId": "task-1", "turn": 1, "attempts": [
                      {"reply": {"content": [{"type": "text", "text": "curator"}]}}
                    ]}
                  ]
                }
                """, StandardCharsets.UTF_8);
        ScriptedModelScript loaded = ScriptedModelScript.load(script);
        Failure ambiguous = assertInstanceOf(Failure.class,
                loaded.complete(request("curation-task-1/curator-1-t1"), 1, update -> {
                }));
        assertEquals(FailureKind.INVALID_RESPONSE, ambiguous.kind());
        assertFalse(ambiguous.retryable());
        assertTrue(ambiguous.message().contains("多个位置"));
    }

    /**
     * 构造最小模型请求。
     *
     * @param id 请求 ID
     * @return 模型请求
     */
    private static ModelRequest request(String id) {
        ModelInput input = new ModelInput(
                new ModelInput.Options("scripted", "scripted-model", Optional.empty(), 64, Optional.empty()),
                "", List.of(), List.of());
        long turn = 1;
        int marker = id.lastIndexOf("-t");
        if (marker >= 0) {
            try {
                turn = Long.parseLong(id.substring(marker + 2));
            } catch (NumberFormatException ignored) {
                turn = 1;
            }
        }
        return new ModelRequest(id, "run-1", Optional.empty(), turn, input);
    }

    /**
     * 读取成功回复的纯文本。
     *
     * @param result 模型尝试结果
     * @return 首个文本块正文
     */
    private static String text(AttemptResult result) {
        Success success = assertInstanceOf(Success.class, result);
        return ((ContentBlock.TextBlock) success.reply().content().getFirst()).text();
    }
}
