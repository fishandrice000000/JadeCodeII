# 结算日报续接

[题面](case.json)包含一次代码勘察和初版规则确认、一次退款规则修订、一次正式实现与验收。第一段完成后的证据发布由试次脚本确认，第三段紧接第二段提交。

从仓库根目录运行 `python3 eval/cases/settlement-continuation/prepare.py` 创建固定起始仓库。源代码位于 [fixture](fixture/README.md)，[独立判分](grader/grade.py)检查跨时区业务日、重复流水、已关账退款和 CSV 原账期。
