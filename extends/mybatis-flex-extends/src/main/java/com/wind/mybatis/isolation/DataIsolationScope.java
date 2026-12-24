package com.wind.mybatis.isolation;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;

/**
 * 单个隔离维度的读取范围；空值集合表示不可见，不限制须显式声明。
 *
 * @param unrestricted 是否不限制当前维度
 * @param values       可见值，不含 null
 * @author wuxp
 * @since 2026-10-16
 */
@NullMarked
public record DataIsolationScope(boolean unrestricted, List<?> values) {

    /**
     * 仅解除当前维度的限制，其他隔离规则仍然生效。
     */
    public static final DataIsolationScope UNRESTRICTED = new DataIsolationScope(true, List.of());

    public DataIsolationScope {
        values = List.copyOf(values);
        if (unrestricted && !values.isEmpty()) {
            throw new IllegalArgumentException("Unrestricted isolation scope must not contain values");
        }
    }

    /**
     * 限定当前维度的单个可见值。租户或工作空间未绑定时，{@code of(null)} 返回空可见范围，
     * 字段规则生成 {@code 1 = 0}。它不会生成 {@code IS NULL}，也不等同于 {@link #UNRESTRICTED}。
     *
     * @param value 当前维度的值，可为 {@code null}
     * @return 只允许该值的范围，值为 {@code null} 时没有可见记录
     */
    public static DataIsolationScope of(@Nullable Object value) {
        List<Object> values = value == null ? List.of() : List.of(value);
        return new DataIsolationScope(false, values);
    }

    /**
     * 按给定值限定当前维度。空集合表示没有可见值，字段规则将其编译为 {@code 1 = 0}。
     *
     * @param values 可见值集合，元素不能为 {@code null}
     * @return 保存这些值的只读快照
     * @throws NullPointerException 集合或其中任一元素为 {@code null}
     */
    public static DataIsolationScope ofValues(Collection<?> values) {
        return new DataIsolationScope(false, List.copyOf(values));
    }

    /**
     * 显式解除当前维度的限制，其他维度和分组规则仍然生效。
     *
     * @return 共享的 {@link #UNRESTRICTED} 实例
     */
    public static DataIsolationScope unrestrictedScope() {
        return UNRESTRICTED;
    }
}
