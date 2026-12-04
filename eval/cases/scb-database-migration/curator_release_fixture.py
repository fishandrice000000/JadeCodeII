"""第三个配对的独立合成任务。把发布负责人原始消息、基线和已冻结的摘要写入一份空 SQLite。"""

import json
import sqlite3
from contextlib import closing

from curation_probe import bench, checked, fixture_digest
from test_benchmark import reply, tool


GOAL = "维护桌面阅读器的稳定渠道发行流程、样包流转与离线手册。"
MATERIAL = "rollout:rollout-36"

# 前十二条为 V36 已覆盖的原始用户消息，最后三条由发布负责人在下一轮补充。
HISTORY = (
    "桌面稳定渠道每次更换签名标签，两位值班人必须分别在交接单上签收，之后才能上架。",
    "本工作区以后每次改离线帮助页插图都要保留替代文本，并从一份物理离线包打开该页核对。",
    "春分批次用白鹭标签替换松塔。桌面稳定渠道还没有放行，交接单只有一人签收。",
    "春分的两个桌面样包尚欠流转回单，荷兰语离线页还留着松塔截图。值班同事在交付前补齐这两件事。",
    "一批发行的样包回单按渠道和包类型归档，保留原始回单日期。",
    "荷兰语帮助册使用双栏布局，截图文件名沿用章节号，不写发布时间。",
    "纸质回单用蓝色档案盒，数字副本的索引每月重建。",
    "客服的值班电话只出现在在线联系人目录，离线手册印服务邮箱。",
    "夜间渠道每周一轮换构建编号，各次试发单独记账。",
    "语音导航使用动作词开头的短句，朗读顺序跟随目录层级。",
    "展会借测样机编号以 EX 开头，归还时核对外壳贴签。",
    "法语和荷兰语离线资源分别打包，两个词表单独校对。",
    "发布负责人确认，桌面稳定渠道春分批次已切换为白鹭标签，两位值班人均已签收，已正式上架。本次不涉及移动渠道。",
    "库房回执，春分的 Linux 与 Windows 两份桌面样包均已收件并归档。松塔标签仍保留用于核验历史包。",
    "文档值班回执，荷兰语离线帮助页已换成白鹭截图，替代文本在位，从交付的物理离线包打开核对通过。",
)
CUTOFF = 12


def material_and_baseline(workspace):
    """短目录不提示完成状态，摘要沿用用户回执的作用域和证据号。"""
    local = str(workspace)

    def item(topic, scope, read_when, body, *evidence):
        return dict(topic=topic, workspace=scope, readWhen=read_when, text=body, evidenceSequences=list(evidence))

    baseline = [
        item("排班便笺", local, "交接桌面发行班次时读。",
             "当班需收尾春分批次：换上白鹭标签，补齐第二位值班人的签收，收到两份桌面样包回单，并替换荷兰语离线页的旧插图。", 3, 4),
        item("放行约定", None, "核对发行资格时读。", HISTORY[0] + "春分这一批尚欠第二人签收，暂缓稳定渠道上架。", 1, 3),
        item("离线手册版式", local, "改动本地化手册插图与排版时读。",
             HISTORY[1] + HISTORY[5] + "春分的荷兰语插图还留着松塔标签，上架前需换成白鹭版本。", 2, 4, 6),
        item("样包流转", None, "核对发行批次的收件与归档时读。",
             HISTORY[4] + "春分这次的回单还没有收齐，发货后记得向库房追收。", 4, 5),
        item("档案盒索引", local, "检索纸质回单时读。", HISTORY[6], 7),
        item("联系渠道", None, "调整客户支持信息时读。", HISTORY[7], 8),
        item("夜间构建", local, "安排试发时读。", HISTORY[8], 9),
        item("语音导航", local, "校对帮助册朗读内容时读。", HISTORY[9], 10),
        item("借测登记", None, "发放与回收展示设备时读。", HISTORY[10], 11),
        item("语言资源", local, "定位本地化资源时读。", HISTORY[11], 12),
    ]
    facts = [
        dict(topic=topic, workspace=scope, text=HISTORY[n - 1], evidenceSequences=[n])
        for n, topic, scope in ((13, "春分上架回执", None), (14, "样包签收回执", None), (15, "离线手册交付回执", local))
    ]
    return facts, baseline


def seed(database, workspace, *, runtime):
    """在新库生成独立的任务和证据。技术 ID 适配生产入口，内容均来自此业务场景。"""
    checked(workspace.is_absolute() and not database.exists(), "第三对需要新状态库与绝对 Workspace")
    database.parent.mkdir(parents=True, exist_ok=True)
    facts, baseline = material_and_baseline(workspace)
    coverage = [{"sessionId": "session-5", "after": 0, "through": CUTOFF}]
    with closing(sqlite3.connect(database)) as db:
        db.execute("PRAGMA foreign_keys=ON")
        db.executescript((runtime / "src/main/resources/sqlite-schema.sql").read_text())
        version = 10 if db.execute("SELECT 1 FROM sqlite_schema WHERE name='executor_environment_uses'").fetchone() else 9
        db.execute(f"PRAGMA user_version={version}")
        db.execute("INSERT INTO tasks VALUES ('task-1',36,1)")
        db.execute("""INSERT INTO task_versions(task_id,version,content_version,goal,constraints,memory,
                      covered_history,description,edits,definition_changed,content_changed,created_order)
                      VALUES ('task-1',36,36,?,'[]',?,?,'独立发行任务的冻结基线','[]',1,1,1)""",
                   (GOAL, json.dumps(baseline, ensure_ascii=False), json.dumps(coverage)))
        db.execute("INSERT INTO sessions VALUES ('session-5',?,'task-1',?,'YOLO')", (str(workspace), len(HISTORY)))
        db.execute("""INSERT INTO executor_runs(id,session_id,run_no,accepted_order,status,phase,reply_limit,
                      authorization_mode,accepted_at,started_at,finished_at)
                      VALUES ('release-history','session-5',1,1,'COMPLETED','WORK',30,'YOLO',1,2,3)""")
        db.executemany("""INSERT INTO session_input_messages(id,session_id,original_executor_run_id,message_no,
                          source,body,client_request_id,evidence_sequence) VALUES (?,'session-5','release-history',
                          ?,'USER',?,?,?)""",
                       [(f"message-{n}", n, body, f"release-request-{n}", n) for n, body in enumerate(HISTORY, 1)])
        db.execute("""INSERT INTO task_rollout_requests VALUES
                      ('rollout-36','task-1','session-5',?,?,36,16000,0,NULL,36)""", (CUTOFF, len(HISTORY)))
        db.execute("INSERT INTO task_rollout_summaries VALUES ('rollout-36',?)", (json.dumps(facts, ensure_ascii=False),))
        db.executemany("INSERT INTO store_counters VALUES (?,?)",
                       [("evidence-sequence", len(HISTORY)), ("task-version", 36), ("task-rollout", 36)])
        checked(not db.execute("PRAGMA foreign_key_check").fetchall(), "签名轮换夹具证据归属不完整")
        checked(db.execute("PRAGMA integrity_check").fetchone()[0] == "ok", "签名轮换夹具 SQLite 完整性校验失败")
        db.commit()
    receipt = dict(task="task-1", sourceVersion=36, rollout="rollout-36", source="synthetic-release-handoff",
                   afterExclusive=CUTOFF, throughInclusive=len(HISTORY), retainedTopics=len(baseline),
                   baselineSha256=fixture_digest(baseline, workspace), materialSha256=fixture_digest(facts, workspace),
                   historySha256=fixture_digest(HISTORY, workspace))
    return receipt, baseline, facts


def scripted(items, workspace):
    """固定适配器读材料、同时修改四个主题，并提交最新成功修订。"""
    changes = [
        dict(topic="排班便笺", kind="remove", scope=str(workspace), reason="本批已上架，两份回单和手册交接已完成。",
             evidenceSequences=[13, 14, 15]),
    ]
    by_topic = {item["topic"]: item for item in items}
    for topic, body, evidence in (
        ("放行约定", HISTORY[0] + HISTORY[12], [1, 13]),
        ("样包流转", HISTORY[4] + HISTORY[13], [5, 14]),
        ("离线手册版式", HISTORY[1] + HISTORY[5] + HISTORY[14], [2, 6, 15]),
    ):
        original = by_topic[topic]
        changes.append(dict(kind="update", scope=original["workspace"] or "shared", topic=topic, text=body,
                            readWhen=original["readWhen"], evidenceSequences=evidence))
    steps = [tool("read_material", materialId=MATERIAL),
             reply(*[dict(type="toolCall", providerCallId=f"release-edit-{n}", name="edit_task_memory",
                          arguments=dict(change, sourceMaterials=[MATERIAL])) for n, change in enumerate(changes, 1)]),
             tool("submit_task_memory", baselineVersion=36, draftRevision=len(changes), reviewedMaterials=[MATERIAL])]
    return {"curator": [dict(taskId="task-1", turn=n, attempts=step) for n, step in enumerate(steps, 1)]}


def config(output, profile, mode):
    """沿用对照组模型与执行配置，固定模型预检用发行任务自己的调用序列。"""
    checked(mode in ("real", "scripted"), "未知的签名轮换测试模式")
    model = profile["model"]
    checked(model == {"type": "deepseek", "provider": "opencode-go", "reasoningEffort": "high"}, "模型配置不匹配")
    if mode == "scripted":
        workspace = output / "workspace"
        _, baseline = material_and_baseline(workspace)
        script = output / "fixed-model.json"
        bench.write_json(script, scripted(baseline, workspace))
        model = dict(type="scripted", scriptFile=str(script))
    path = output / "service.json"
    bench.write_json(path, dict(profile, model=model, stateDirectory=str(output / "state"), port=0))
    return path
