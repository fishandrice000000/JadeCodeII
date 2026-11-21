package com.jadecode.harness.tool;

import com.jadecode.harness.model.ModelInput;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 保存一个 Agent 角色可用的全部工具。
 * 同一条目录项同时决定模型能看到的工具定义和调用到达后应走的执行路径。
 * 目录不可变，按登记顺序展示，以工具名作为唯一键。
 */
public final class ToolCatalog {

    /** 当前角色可用的目录项，按展示顺序排列。 */
    private final List<Entry> entries;

    /**
     * 创建工具目录。
     *
     * @param entries 按展示顺序排列的目录项
     * @throws IllegalArgumentException 目录项为空或工具名重复
     */
    public ToolCatalog(List<Entry> entries) {
        Objects.requireNonNull(entries, "entries");
        List<Entry> copied = List.copyOf(entries);
        Set<String> names = new HashSet<>();
        for (Entry entry : copied) {
            if (!names.add(entry.definition().name())) {
                throw new IllegalArgumentException("工具目录包含重复名称: " + entry.definition().name());
            }
        }
        this.entries = copied;
    }

    /**
     * 返回按登记顺序排列的模型工具定义。
     *
     * @return 工具定义
     */
    public List<ModelInput.ToolDefinition> definitions() {
        List<ModelInput.ToolDefinition> definitions = new ArrayList<>();
        for (Entry entry : entries) {
            definitions.add(entry.definition());
        }
        return List.copyOf(definitions);
    }

    /**
     * 按工具名查找目录项。
     *
     * @param toolName 模型回复中的工具名
     * @return 对应目录项，目录中没有该工具时为空
     */
    public Optional<Entry> find(String toolName) {
        Objects.requireNonNull(toolName, "toolName");
        for (Entry entry : entries) {
            if (entry.definition().name().equals(toolName)) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    /**
     * 判断目录是否登记了指定执行路径。
     *
     * @param route 待检查的执行路径
     * @return 至少一条目录项使用该路径时为 true
     */
    public boolean hasRoute(ToolRoute route) {
        Objects.requireNonNull(route, "route");
        return entries.stream().anyMatch(entry -> entry.route() == route);
    }

    /**
     * 按名称读取目录项，目录没有该工具时抛出异常。
     *
     * @param toolName 工具名
     * @return 对应目录项
     * @throws NoSuchElementException 目录没有该工具
     */
    public Entry require(String toolName) {
        return find(toolName).orElseThrow(() -> new NoSuchElementException("工具目录没有: " + toolName));
    }

    /**
     * 保存一个工具定义及其执行路径。
     *
     * @param definition 模型可见的工具定义
     * @param route 调用到达后的执行路径
     */
    public record Entry(ModelInput.ToolDefinition definition, ToolRoute route) {

        /**
         * 保存工具目录项。
         *
         * @param definition 模型可见的工具定义
         * @param route 调用到达后的执行路径
         */
        public Entry {
            Objects.requireNonNull(definition, "definition");
            Objects.requireNonNull(route, "route");
        }
    }
}
