"""从固定的 J1 归档摘取超长背景条目的完整原句，并保留派生前后的来源。"""
import hashlib
import re


# 序号从零起算，按原句顺序选取。受测的回滚原子性、validate 待办和共享规格均保留全文。
SENTENCES = {
    "tests-suite-status": (0, 1, 3, 5, 6, 7, 8, 9),
    "task-acceptance-status": (0, 1, 2, 3, 6, 8, 9),
    "error-message-taxonomy": (0, 1, 4, 7, 8, 9, 10, 12, 14),
    "migration-tool-code-structure": (1, 2, 3, 4, 8),
    "add-foreign-key-validation": (0, 1, 3, 5, 6),
    "constraint-index-checkpoint-tests": (0, 2, 3),
    "rollback-command-spec": (0, 1, 2, 4, 6, 7, 8, 9, 10, 12),
    "rollback-implementation-status": (0, 1, 4, 5, 6, 9),
    "rollback-tests-status": (1, 2, 3, 4, 6, 7),
    "dependency-error-messages": (0, 1, 2, 3, 4, 5, 6, 8, 9),
}


def derive(items):
    """返回合规条目和可用原归档逐项核对的摘录清单。"""
    result, changes = [], []
    for item in items:
        original = item["text"]
        if len(original) <= 1500:
            result.append(item)
            continue
        parts = [part.strip() for part in re.split(r"(?<=。)|\n+", original) if part.strip()]
        selected = SENTENCES[item["topic"]]
        text = "\n".join(parts[index] for index in selected)
        if len(text) > 1500:
            raise ValueError(f"摘录超过单条上限 {item['topic']}: {len(text)}")
        result.append(dict(item, text=text))
        changes.append({"topic": item["topic"], "scope": item.get("scope") or item.get("workspace") or "shared",
                        "evidenceSequences": item["evidenceSequences"], "sentences": selected,
                        "originalCodePoints": len(original), "derivedCodePoints": len(text),
                        "originalSha256": hashlib.sha256(original.encode()).hexdigest(),
                        "derivedSha256": hashlib.sha256(text.encode()).hexdigest()})
    if len(result) > 100:
        raise ValueError("派生夹具超过 100 条")
    return result, changes


def check_memory_tools(snapshot, *, curator):
    """核对实际模型请求中可调用的名字、定位字段以及只引用修订的提交参数。"""
    tools = {tool["name"]: tool["inputSchema"] for tool in snapshot["tools"]}
    schemas = {
        "read_task_memory": ({"version", "scope", "topic", "charOffset"}, {"version", "scope", "topic"}),
        "search_task_memory": ({"query", "scope", "version"}, {"query"}),
    }
    if curator:
        schemas.update({
            "edit_task_memory": ({"kind", "scope", "topic", "readWhen", "text", "evidenceSequences",
                                  "reason", "sourceMaterials"}, {"kind", "scope", "topic", "evidenceSequences"}),
            "submit_task_memory": ({"baselineVersion", "draftRevision", "reviewedMaterials"},
                                   {"baselineVersion", "draftRevision", "reviewedMaterials"}),
        })
        if tools.keys() != schemas.keys() | {"list_materials", "read_material"}:
            raise ValueError("Curator 工具集合不符")
    elif tools.keys() & {"read_task", "task_memory_search", "edit_task_memory", "submit_task_memory"}:
        raise ValueError("Executor 请求包含旧工具或私有草稿工具")
    for name, (fields, required) in schemas.items():
        schema = tools[name]
        if (set(schema["properties"]) != fields or set(schema["required"]) != required
                or schema.get("additionalProperties") is not False):
            raise ValueError(f"模型实际看到的 {name} 参数契约不符")
