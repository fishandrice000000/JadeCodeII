package com.jadecode.harness.runtime;

/** 标识 Runtime 当前推进的 Agent 角色，用于选择该角色的工具目录。 */
public enum AgentRole {
    /** 处理用户请求和验收后修复的执行角色。 */
    EXECUTOR,
    /** 对一次正式提交进行独立验收的角色。 */
    VERIFIER
}
