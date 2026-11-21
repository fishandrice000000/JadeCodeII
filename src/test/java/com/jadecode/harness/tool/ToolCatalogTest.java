package com.jadecode.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.jadecode.harness.model.ModelInput;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 验证工具目录的展示顺序、唯一名称和执行路径查找。
 */
class ToolCatalogTest {

    /**
     * 目录按登记顺序展示，并按名称返回同一份定义对应的执行路径。
     */
    @Test
    void keepsOrderAndFindsEntryWithRoute() {
        ModelInput.ToolDefinition read = definition("read_file");
        ModelInput.ToolDefinition shell = definition("shell");
        ToolCatalog catalog = new ToolCatalog(List.of(
                new ToolCatalog.Entry(read, ToolRoute.SANDBOX),
                new ToolCatalog.Entry(shell, ToolRoute.CONTEXT)));

        assertEquals(List.of("read_file", "shell"),
                catalog.definitions().stream().map(ModelInput.ToolDefinition::name).toList());
        assertEquals(Optional.of(ToolRoute.SANDBOX), catalog.find("read_file").map(ToolCatalog.Entry::route));
        assertTrue(catalog.find("missing").isEmpty());
        assertTrue(catalog.hasRoute(ToolRoute.CONTEXT));
    }

    /**
     * 重复工具名在构造目录时被拒绝。
     */
    @Test
    void rejectsDuplicateNames() {
        ModelInput.ToolDefinition read = definition("read_file");
        assertThrows(IllegalArgumentException.class, () -> new ToolCatalog(List.of(
                new ToolCatalog.Entry(read, ToolRoute.SANDBOX),
                new ToolCatalog.Entry(read, ToolRoute.CONTEXT))));
    }

    /**
     * 创建最小工具定义。
     *
     * @param name 工具名
     * @return 工具定义
     */
    private static ModelInput.ToolDefinition definition(String name) {
        return new ModelInput.ToolDefinition(name, name, JsonNodeFactory.instance.objectNode());
    }
}
