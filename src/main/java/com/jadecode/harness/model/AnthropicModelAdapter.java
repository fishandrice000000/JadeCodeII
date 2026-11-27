package com.jadecode.harness.model;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonMissing;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicInvalidDataException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageDeltaUsage;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.ThinkingBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.Usage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jadecode.harness.model.ContentBlock.TextBlock;
import com.jadecode.harness.model.ContentBlock.ThinkingBlock;
import com.jadecode.harness.model.ContentBlock.ToolCallBlock;
import com.jadecode.harness.model.ContentBlock.ToolResultContent;
import com.jadecode.harness.model.ModelAdapter.AttemptResult;
import com.jadecode.harness.model.ModelAdapter.Failure;
import com.jadecode.harness.model.ModelAdapter.FailureKind;
import com.jadecode.harness.model.ModelAdapter.StreamUpdate;
import com.jadecode.harness.model.ModelAdapter.Success;
import com.jadecode.harness.model.ModelAdapter.TextDelta;
import com.jadecode.harness.model.ModelAdapter.ToolArgumentsDelta;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 按 Anthropic Messages 协议访问 DeepSeek V4.1 Flash 的真实适配器。
 * 供应商端点决定 Base URL、认证与请求头：DeepSeek 官方 API 使用 x-api-key，
 * OpenCode Go 使用 Bearer 认证、独立的 User-Agent 和每次请求携带的稳定 x-opencode-session 会话头。
 * 请求按快照中的供应商、模型与设置发送，相邻用户角色消息按原块顺序合并，
 * 同批工具结果因此仍位于追加文本之前。流式回复边发出展示片段边组装完整消息，
 * 工具参数以文本累积并在块结束时解析为单个 JSON 对象，思考块保留协议续接所需的原载荷。
 * 供应商与流读取错误映射为 {@link FailureKind}，线程中断以 {@link InterruptedException} 返回。
 */
public final class AnthropicModelAdapter implements ModelAdapter {

    /** 解析工具参数 JSON 使用的映射器。 */
    private static final JsonMapper JSON = new JsonMapper();

    /** 构造思考载荷使用的节点工厂。 */
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** 各供应商的端点配置，按请求快照中的供应商标识取用。 */
    private final Map<String, Endpoint> endpoints;

    /** 各供应商已构建的 SDK 客户端，认证与固定请求头在客户端上设置。 */
    private final Map<String, AnthropicClient> clients;

    /**
     * 按端点配置创建适配器，每个供应商构建一个独立客户端。
     *
     * @param configured 供应商端点列表，供应商标识唯一
     * @throws IllegalArgumentException 出现重复的供应商标识
     */
    public AnthropicModelAdapter(List<Endpoint> configured) {
        Objects.requireNonNull(configured, "configured");
        Map<String, Endpoint> endpointMap = new LinkedHashMap<>();
        Map<String, AnthropicClient> clientMap = new LinkedHashMap<>();
        for (Endpoint endpoint : configured) {
            if (endpointMap.put(endpoint.provider(), endpoint) != null) {
                throw new IllegalArgumentException("供应商端点重复: " + endpoint.provider());
            }
            clientMap.put(endpoint.provider(), buildClient(endpoint));
        }
        this.endpoints = Collections.unmodifiableMap(endpointMap);
        this.clients = Collections.unmodifiableMap(clientMap);
    }

    /**
     * 向所选供应商发送一次流式请求并组装完整回复。
     * 展示片段按收到的顺序交给回调；工具参数片段在内容块结束时校验为单个完整 JSON 对象。
     * 响应缺少结束标记、断流、参数不完整或服务拒绝时返回对应的 {@link Failure}。
     *
     * @param request 由 Harness 固定的请求位置和输入
     * @param attemptNumber Runtime 本次发起前已提交的尝试序号，从一开始
     * @param onUpdate 接收本次尝试的展示片段，回调发生在本次调用返回之前
     * @return 组装完成的完整回复或可识别的模型错误
     * @throws IllegalArgumentException 尝试序号小于一、供应商标识未配置，
     *         或 OpenCode Go 请求缺少稳定的会话标识
     * @throws InterruptedException 在等待或接收模型回复时执行线程被中断
     */
    @Override
    public AttemptResult complete(ModelRequest request, int attemptNumber, Consumer<StreamUpdate> onUpdate)
            throws InterruptedException {
        Objects.requireNonNull(onUpdate, "onUpdate");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("Attempt numbering starts at one");
        }
        return prepare(request).send(attemptNumber, onUpdate);
    }

    /**
     * 校验供应商端点和会话头，并按固定输入构造 SDK 请求。
     *
     * @param request 由 Harness 固定的请求位置和输入
     * @return 准备完成、可在尝试登记后发送的请求
     * @throws IllegalArgumentException 请求缺少所需的端点或会话头，或无法转换为协议参数
     */
    @Override
    public PreparedCall prepare(ModelRequest request) {
        Objects.requireNonNull(request, "request");
        ModelInput input = request.input();
        ModelInput.Options options = input.options();
        Endpoint endpoint = endpoints.get(options.provider());
        if (endpoint == null) {
            throw new IllegalArgumentException("未配置的模型供应商: " + options.provider());
        }
        if (endpoint.auth() == Auth.OPENCODE_GO && options.providerSessionId().isEmpty()) {
            throw new IllegalArgumentException("OpenCode Go 请求需要稳定的会话标识: " + request.id());
        }
        MessageCreateParams params = toParams(endpoint, input);
        return (attempt, onUpdate) -> send(clients.get(endpoint.provider()), params, onUpdate);
    }

    /**
     * 发送一次准备好的请求。完整流结束后组装回复与四项用量，异常结束时交付具体失败原因。
     *
     * @param client 请求使用的供应商 SDK 客户端
     * @param params 已校验的协议参数
     * @param onUpdate 按事件顺序接收展示片段的回调
     * @return 完整回复及用量，或一次失败
     * @throws InterruptedException 线程在等待或接收回复时被中断
     */
    private static AttemptResult send(AnthropicClient client, MessageCreateParams params,
            Consumer<StreamUpdate> onUpdate) throws InterruptedException {
        MessageAccumulator accumulator = MessageAccumulator.create();
        Map<Long, ToolBuffer> tools = new HashMap<>();
        Set<Long> openBlocks = new HashSet<>();
        boolean sawEvent = false;
        boolean messageStop = false;
        try (var response = client.messages().createStreaming(params)) {
            var events = response.stream().iterator();
            while (events.hasNext()) {
                RawMessageStreamEvent event = events.next();
                sawEvent = true;
                if (event.isContentBlockStart()) {
                    var start = event.asContentBlockStart();
                    openBlocks.add(start.index());
                    if (start.contentBlock().isToolUse()) {
                        var tool = start.contentBlock().asToolUse();
                        tools.put(start.index(), new ToolBuffer(tool.id(), tool.name()));
                        // 开始事件只宣布调用身份，参数片段从后续增量中累积；开始块的输入对象只是协议占位符。
                        onUpdate.accept(new ToolArgumentsDelta(tool.id(), tool.name(), ""));
                    } else if (start.contentBlock().isText()
                            && !start.contentBlock().asText().text().isEmpty()) {
                        onUpdate.accept(new TextDelta(start.contentBlock().asText().text()));
                    }
                } else if (event.isContentBlockDelta()) {
                    var update = event.asContentBlockDelta();
                    if (!openBlocks.contains(update.index())) {
                        return new Failure(FailureKind.INVALID_RESPONSE, true, "模型流对未打开的内容块发送片段",
                                Optional.empty());
                    }
                    var delta = update.delta();
                    if (delta.isInputJson() && tools.containsKey(update.index())) {
                        String fragment = delta.asInputJson().partialJson();
                        ToolBuffer buffer = tools.get(update.index());
                        buffer.json().append(fragment);
                        onUpdate.accept(new ToolArgumentsDelta(buffer.providerCallId(), buffer.toolName(), fragment));
                    } else if (delta.isText() && !delta.asText().text().isEmpty()) {
                        onUpdate.accept(new TextDelta(delta.asText().text()));
                    }
                } else if (event.isContentBlockStop()) {
                    long index = event.asContentBlockStop().index();
                    if (!openBlocks.remove(index)) {
                        return new Failure(FailureKind.INVALID_RESPONSE, true, "模型流对未打开的内容块发送结束",
                                Optional.empty());
                    }
                    ToolBuffer buffer = tools.get(index);
                    if (buffer != null) {
                        try {
                            buffer.resolve(parseArguments(buffer.json().toString()));
                        } catch (IllegalStateException invalid) {
                            return new Failure(FailureKind.INVALID_TOOL_ARGUMENTS, true,
                                    "工具参数片段未组装成完整的 JSON 对象: " + buffer.toolName(), Optional.empty());
                        }
                    }
                } else if (event.isMessageStop()) {
                    if (!openBlocks.isEmpty()) {
                        return new Failure(FailureKind.INVALID_RESPONSE, true, "模型流结束时仍有未闭合的内容块",
                                Optional.empty());
                    }
                    messageStop = true;
                }
                accumulator.accumulate(withOptionalUsage(event));
            }
            if (!messageStop) {
                return new Failure(FailureKind.MISSING_COMPLETION, true, "模型回复缺少结束标记", Optional.empty());
            }
            var message = accumulator.message();
            return new Success(toInternalMessage(message, tools), tokenUsage(message.usage()), stopReason(message));
        } catch (AnthropicServiceException failure) {
            int status = failure.statusCode();
            return new Failure(FailureKind.REQUEST_FAILED, status == 429 || status >= 500,
                    "模型服务拒绝请求 (HTTP " + status + "): " + failure.getMessage(), Optional.of(status));
        } catch (AnthropicInvalidDataException failure) {
            return new Failure(FailureKind.INVALID_RESPONSE, true, "模型响应结构不完整: " + failure.getMessage(),
                    Optional.empty());
        } catch (AnthropicException failure) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("模型请求等待被中断");
            }
            if (timedOut(failure)) {
                return new Failure(FailureKind.TIMEOUT, true, "等待或接收模型回复超时", Optional.empty());
            }
            return new Failure(sawEvent ? FailureKind.STREAM_INTERRUPTED : FailureKind.REQUEST_FAILED, true,
                    sawEvent ? "接收模型回复期间连接中断" : "模型请求发送失败", Optional.empty());
        } catch (IllegalStateException failure) {
            return new Failure(messageStop ? FailureKind.INVALID_RESPONSE : FailureKind.MISSING_COMPLETION, true,
                    "模型流未形成完整回复: " + failure.getMessage(), Optional.empty());
        }
    }

    /**
     * 允许供应商省略整个 usage 对象。SDK 累积器需要用量对象，空对象中的计数都保持缺失。
     * 已有的累计字段由 SDK 按最新已上报值合并。
     *
     * @param event 供应商发出的流事件
     * @return 可交给 SDK 累积器的事件
     */
    private static RawMessageStreamEvent withOptionalUsage(RawMessageStreamEvent event) {
        if (event.isMessageStart()) {
            var message = event.asMessageStart().message();
            if (message._usage().asKnown().isEmpty()) {
                Usage empty = Usage.builder()
                        .cacheCreation(JsonMissing.of()).cacheCreationInputTokens(JsonMissing.of())
                        .cacheReadInputTokens(JsonMissing.of()).inferenceGeo(JsonMissing.of())
                        .inputTokens(JsonMissing.of()).outputTokens(JsonMissing.of())
                        .outputTokensDetails(JsonMissing.of()).serverToolUse(JsonMissing.of())
                        .serviceTier(JsonMissing.of()).build();
                return RawMessageStreamEvent.ofMessageStart(message.toBuilder().usage(empty).build());
            }
        } else if (event.isMessageDelta()) {
            var delta = event.asMessageDelta();
            if (delta._usage().asKnown().isEmpty()) {
                MessageDeltaUsage empty = MessageDeltaUsage.builder()
                        .inputTokens(JsonMissing.of()).outputTokens(JsonMissing.of())
                        .cacheCreationInputTokens(JsonMissing.of()).cacheReadInputTokens(JsonMissing.of())
                        .outputTokensDetails(JsonMissing.of()).serverToolUse(JsonMissing.of()).build();
                return RawMessageStreamEvent.ofMessageDelta(delta.toBuilder().usage(empty).build());
            }
        }
        return event;
    }

    /**
     * 检查 SDK 异常链是否含网络超时。调用方先处理线程中断。
     *
     * @param failure SDK 报告的请求异常
     * @return 底层连接超时异常存在时为真
     */
    private static boolean timedOut(AnthropicException failure) {
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedIOException) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按端点的认证方式构建 SDK 客户端。每次调用只发起一次 SDK 尝试，由 Harness 负责重试。
     *
     * @param endpoint 供应商端点配置
     * @return 已固定 Base URL、认证与请求头的客户端
     */
    private static AnthropicClient buildClient(Endpoint endpoint) {
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder().baseUrl(endpoint.baseUrl())
                .maxRetries(0);
        if (endpoint.auth() == Auth.OPENCODE_GO) {
            builder.authToken(endpoint.apiKey()).replaceHeaders("User-Agent", "jadecodeii/0.1.0")
                    .putHeader("x-opencode-client", "jadecodeii");
        } else {
            builder.apiKey(endpoint.apiKey());
        }
        return builder.build();
    }

    /**
     * 将固定输入转换为协议请求参数。指定思考档位时开启思考并提交该档位。
     *
     * @param endpoint 本次使用的供应商端点
     * @param input 已固定的完整模型输入
     * @return 可发送的请求参数
     */
    private static MessageCreateParams toParams(Endpoint endpoint, ModelInput input) {
        ModelInput.Options options = input.options();
        MessageCreateParams.Builder builder = MessageCreateParams.builder()
                .model(options.model())
                .maxTokens(options.maxOutputTokens())
                .messages(toMessageParams(input.messages()));
        options.reasoningEffort().ifPresent(effort -> {
            builder.thinking(ThinkingConfigAdaptive.builder().build());
            builder.outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.of(effort)).build());
        });
        if (endpoint.auth() == Auth.OPENCODE_GO) {
            builder.putAdditionalHeader("x-opencode-session", options.providerSessionId().orElseThrow());
        }
        if (!input.systemInstructions().isBlank()) {
            builder.system(input.systemInstructions());
        }
        if (!input.tools().isEmpty()) {
            builder.tools(input.tools().stream().map(AnthropicModelAdapter::toSdkTool).map(ToolUnion::ofTool)
                    .toList());
        }
        return builder.build();
    }

    /**
     * 将有序消息转换为协议消息参数，相邻用户角色消息按原块顺序合并为一条。
     * 合并保持各消息内部的内容块顺序，同批工具结果因此仍位于追加文本之前。
     *
     * @param messages 按发送顺序排列的上下文消息
     * @return 合并后的协议消息参数
     */
    private static List<MessageParam> toMessageParams(List<Message> messages) {
        List<MessageParam> params = new ArrayList<>();
        List<ContentBlockParam> userBuffer = null;
        for (Message message : messages) {
            if (message.role() == Message.Role.USER) {
                if (userBuffer == null) {
                    userBuffer = new ArrayList<>();
                }
                for (ContentBlock block : message.content()) {
                    userBuffer.add(toContentBlockParam(block));
                }
            } else {
                if (userBuffer != null) {
                    params.add(userParam(userBuffer));
                    userBuffer = null;
                }
                List<ContentBlockParam> blocks = new ArrayList<>();
                for (ContentBlock block : message.content()) {
                    blocks.add(toContentBlockParam(block));
                }
                params.add(MessageParam.builder().role(MessageParam.Role.ASSISTANT)
                        .contentOfBlockParams(blocks).build());
            }
        }
        if (userBuffer != null) {
            params.add(userParam(userBuffer));
        }
        return params;
    }

    /**
     * 用已合并的内容块构造用户角色的协议消息参数。
     *
     * @param blocks 合并后的有序内容块参数
     * @return 用户角色的协议消息参数
     */
    private static MessageParam userParam(List<ContentBlockParam> blocks) {
        return MessageParam.builder().role(MessageParam.Role.USER).contentOfBlockParams(List.copyOf(blocks))
                .build();
    }

    /**
     * 将一个内部内容块转换为协议参数块，保留配对标识、完整参数和思考载荷。
     *
     * @param block 内部消息中的单个有序内容块
     * @return 与原内容块类型对应的协议参数块
     * @throws IllegalArgumentException 思考块载荷缺少 thinking 字段
     */
    private static ContentBlockParam toContentBlockParam(ContentBlock block) {
        return switch (block) {
            case TextBlock text -> ContentBlockParam.ofText(text.text());
            case ThinkingBlock thinking -> ContentBlockParam.ofThinking(toThinkingParam(thinking.payload()));
            case ToolCallBlock call -> ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                    .id(call.providerCallId()).name(call.name()).input(toSdkInput(call.arguments())).build());
            case ToolResultContent result -> ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                    .toolUseId(result.providerCallId()).content(result.content()).build());
        };
    }

    /**
     * 将持久化的思考载荷转换回协议思考块参数，保留正文、签名和其他原字段。
     *
     * @param payload 思考块的原始 JSON 载荷
     * @return 协议思考块参数
     * @throws IllegalArgumentException 载荷缺少 thinking 字段
     */
    private static ThinkingBlockParam toThinkingParam(ObjectNode payload) {
        JsonNode thinking = payload.get("thinking");
        if (thinking == null || !thinking.isTextual()) {
            throw new IllegalArgumentException("思考块载荷缺少 thinking 字段");
        }
        ThinkingBlockParam.Builder builder = ThinkingBlockParam.builder().thinking(thinking.asText());
        JsonNode signature = payload.get("signature");
        if (signature != null && signature.isTextual()) {
            builder.signature(signature.asText());
        } else {
            // 协议构建器要求显式声明缺失的签名，不补默认值。
            builder.signature(JsonMissing.of());
        }
        for (Map.Entry<String, JsonNode> field : payload.properties()) {
            if (!Set.of("type", "thinking", "signature").contains(field.getKey())) {
                builder.putAdditionalProperty(field.getKey(), JsonValue.fromJsonNode(field.getValue()));
            }
        }
        return builder.build();
    }

    /**
     * 将工具参数对象逐字段转换为协议输入对象。
     *
     * @param arguments 完整的工具参数 JSON 对象
     * @return 保留全部字段的协议工具输入
     */
    private static ToolUseBlockParam.Input toSdkInput(ObjectNode arguments) {
        ToolUseBlockParam.Input.Builder builder = ToolUseBlockParam.Input.builder();
        for (Map.Entry<String, JsonNode> field : arguments.properties()) {
            builder.putAdditionalProperty(field.getKey(), JsonValue.fromJsonNode(field.getValue()));
        }
        return builder.build();
    }

    /**
     * 将工具定义转换为协议工具声明，保留完整 JSON Schema 的根级字段。
     *
     * @param tool 向模型声明的一个工具
     * @return 含完整 Schema 的协议工具
     */
    private static Tool toSdkTool(ModelInput.ToolDefinition tool) {
        ObjectNode schema = tool.inputSchema();
        Tool.InputSchema.Builder inputBuilder = Tool.InputSchema.builder();
        if (schema.has("type")) {
            inputBuilder.type(JsonValue.fromJsonNode(schema.get("type")));
        }
        if (schema.path("properties").isObject()) {
            Tool.InputSchema.Properties.Builder properties = Tool.InputSchema.Properties.builder();
            for (Map.Entry<String, JsonNode> field : schema.get("properties").properties()) {
                properties.putAdditionalProperty(field.getKey(), JsonValue.fromJsonNode(field.getValue()));
            }
            inputBuilder.properties(properties.build());
        }
        if (schema.path("required").isArray()) {
            List<String> required = new ArrayList<>();
            schema.get("required").forEach(value -> required.add(value.asText()));
            inputBuilder.required(required);
        }
        for (Map.Entry<String, JsonNode> field : schema.properties()) {
            if (!Set.of("type", "properties", "required").contains(field.getKey())) {
                inputBuilder.putAdditionalProperty(field.getKey(), JsonValue.fromJsonNode(field.getValue()));
            }
        }
        return Tool.builder().name(tool.name()).description(tool.description()).inputSchema(inputBuilder.build())
                .build();
    }

    /**
     * 把 SDK 组装的完整消息转换为内部助手消息，工具参数取自流内累计并已校验的原始文本。
     * 无法表达的回复块跳过并在标准错误流提示。
     *
     * @param message SDK 组装完成的消息
     * @param tools 各内容块下标对应的工具缓冲
     * @return 含原顺序内容块的助手消息
     * @throws IllegalStateException 工具调用缺少已解析的参数
     */
    private static Message toInternalMessage(com.anthropic.models.messages.Message message,
            Map<Long, ToolBuffer> tools) {
        List<ContentBlock> blocks = new ArrayList<>();
        List<com.anthropic.models.messages.ContentBlock> content = message.content();
        for (int index = 0; index < content.size(); index++) {
            com.anthropic.models.messages.ContentBlock block = content.get(index);
            if (block.isText()) {
                blocks.add(new TextBlock(block.asText().text()));
            } else if (block.isToolUse()) {
                ToolBuffer buffer = tools.get((long) index);
                if (buffer == null || buffer.resolved() == null) {
                    throw new IllegalStateException("工具调用缺少已解析的参数: 下标 " + index);
                }
                blocks.add(new ToolCallBlock(buffer.providerCallId(), buffer.toolName(), buffer.resolved()));
            } else if (block.isThinking()) {
                blocks.add(new ThinkingBlock(thinkingPayload(block.asThinking())));
            } else {
                System.err.println("[Warning] 不支持的模型回复块: " + block.type());
            }
        }
        return new Message(Message.Role.ASSISTANT, blocks, Optional.empty());
    }

    /**
     * 读取完整响应里的四个累计用量字段，分别保留明确的零和缺失字段。
     *
     * @param usage SDK 已合并的流式用量
     * @return 四项已报告的非负用量
     */
    private static TokenUsage tokenUsage(Usage usage) {
        return new TokenUsage(usage._inputTokens().asKnown().filter(count -> count >= 0),
                usage._cacheReadInputTokens().asKnown().filter(count -> count >= 0),
                usage._cacheCreationInputTokens().asKnown().filter(count -> count >= 0),
                usage._outputTokens().asKnown().filter(count -> count >= 0));
    }

    /**
     * 读取供应商声明的结束原因，供调用方识别被输出额度截断的回复。
     * 结束原因缺失或不是协议字符串时返回空值，不因此丢弃已经组装完成的回复。
     *
     * @param message 组装完成的 SDK 消息
     * @return 结束原因文本，例如 {@code end_turn} 或 {@code max_tokens}
     */
    private static Optional<String> stopReason(com.anthropic.models.messages.Message message) {
        try {
            return message.stopReason().map(reason -> reason.asString());
        } catch (RuntimeException missing) {
            return Optional.empty();
        }
    }

    /**
     * 从 SDK 思考块构造保留原载荷的 JSON 对象。
     *
     * @param thinking SDK 返回的思考块
     * @return 含 thinking 正文与可选签名的思考载荷
     */
    private static ObjectNode thinkingPayload(com.anthropic.models.messages.ThinkingBlock thinking) {
        ObjectNode payload = NODES.objectNode();
        payload.put("type", "thinking");
        payload.put("thinking", thinking.thinking());
        var signature = thinking._signature();
        if (!signature.isMissing() && !signature.isNull()) {
            payload.put("signature", thinking.signature());
        }
        return payload;
    }

    /**
     * 把工具参数的累计文本解析为单个完整 JSON 对象，空白按无参工具处理。
     *
     * @param json 块结束时累计的参数文本
     * @return 完整的参数对象
     * @throws IllegalStateException 文本不是单个完整的 JSON 对象
     */
    private static ObjectNode parseArguments(String json) {
        if (json.isBlank()) {
            return NODES.objectNode();
        }
        try {
            JsonNode value = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
            if (value != null && value.isObject()) {
                return (ObjectNode) value.deepCopy();
            }
        } catch (JsonProcessingException invalid) {
            // 统一按参数不完整处理
        }
        throw new IllegalStateException("工具参数不是单个完整的 JSON 对象");
    }

    /**
     * 保存一个供应商端点的连接配置。
     *
     * @param provider 请求快照中使用的供应商标识
     * @param baseUrl Anthropic Messages 协议的 Base URL
     * @param apiKey 认证凭据，由运行配置提供
     * @param auth 认证与请求头方式
     */
    public record Endpoint(String provider, String baseUrl, String apiKey, Auth auth) {

        /**
         * 保存端点身份与连接方式。
         *
         * @param provider 请求快照中使用的供应商标识
         * @param baseUrl Anthropic Messages 协议的 Base URL
         * @param apiKey 认证凭据，由运行配置提供
         * @param auth 认证与请求头方式
         * @throws IllegalArgumentException 任一字段为空白
         */
        public Endpoint {
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(baseUrl, "baseUrl");
            Objects.requireNonNull(apiKey, "apiKey");
            Objects.requireNonNull(auth, "auth");
            if (provider.isBlank() || baseUrl.isBlank() || apiKey.isBlank()) {
                throw new IllegalArgumentException("Endpoint fields cannot be blank");
            }
        }
    }

    /** 表示端点使用的认证与请求头方式。 */
    public enum Auth {
        /** DeepSeek 官方 API 的 x-api-key 认证。 */
        API_KEY,
        /** OpenCode Go 的 Bearer 认证与独立 User-Agent。 */
        OPENCODE_GO
    }

    /**
     * 累积一条工具调用的流式片段，并在内容块结束时固定解析结果。
     * 解析前的累计文本不交给完整回复，避免使用被截断或非法的参数执行工具。
     */
    private static final class ToolBuffer {

        /** 供应商用于配对调用与结果的调用 ID。 */
        private final String providerCallId;

        /** 内容块开始事件中读到的工具名。 */
        private final String toolName;

        /** 按文本累积的参数 JSON 片段。 */
        private final StringBuilder json = new StringBuilder();

        /** 内容块结束时解析出的完整参数对象，尚未解析时为空。 */
        private ObjectNode resolved;

        /**
         * 为一条工具调用建立累积缓冲。
         *
         * @param providerCallId 供应商调用 ID
         * @param toolName 工具名
         */
        private ToolBuffer(String providerCallId, String toolName) {
            this.providerCallId = Objects.requireNonNull(providerCallId, "providerCallId");
            this.toolName = Objects.requireNonNull(toolName, "toolName");
        }

        /**
         * 返回供应商调用 ID。
         *
         * @return 用于配对调用与结果的调用 ID
         */
        private String providerCallId() {
            return providerCallId;
        }

        /**
         * 返回工具名。
         *
         * @return 内容块开始事件中的工具名
         */
        private String toolName() {
            return toolName;
        }

        /**
         * 返回参数片段的累计缓冲。
         *
         * @return 按文本累积的参数 JSON
         */
        private StringBuilder json() {
            return json;
        }

        /**
         * 返回已解析的完整参数。
         *
         * @return 内容块结束时解析出的参数对象，尚未解析时为空
         */
        private ObjectNode resolved() {
            return resolved;
        }

        /**
         * 固定内容块结束时的解析结果。
         *
         * @param arguments 从累计文本解析出的完整参数对象
         */
        private void resolve(ObjectNode arguments) {
            this.resolved = Objects.requireNonNull(arguments, "arguments");
        }
    }
}
