# 结算日报

`ledger.importer.read_events` 从 CSV 读取支付和退款事件。金额使用十进制数，时间带时区。
`ledger.report.build_report` 生成日报汇总，`ledger.export.render_csv` 输出 CSV。

事件列依次为 `event_id,kind,order_id,occurred_at,amount`。`kind` 为 `payment` 或 `refund`，退款输入金额为正数。
日报的 `origin_day` 留给需要追踪原账期的记录。`closed_days` 接收已关账业务日的 ISO 日期。
