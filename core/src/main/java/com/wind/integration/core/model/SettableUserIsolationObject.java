package com.wind.integration.core.model;

import java.io.Serializable;

/**
 * 支持设置用户归属的对象，供插入填充等场景使用。
 *
 * @param <U> 对象 ID 与用户 ID 的类型
 * @author wuxp
 * @date 2026-12-21 10:03
 */
public interface SettableUserIsolationObject<U extends Serializable> extends UserIsolationObject<U> {

    /**
     * 设置对象所属的用户。
     *
     * @param userId 对象所属的用户 ID，传入 {@code null} 表示解除绑定
     */
    void setUserId(U userId);
}
