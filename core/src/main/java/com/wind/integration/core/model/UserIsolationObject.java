package com.wind.integration.core.model;

import java.io.Serializable;

/**
 * 声明对象所属的用户，供按用户归属隔离数据时读取。
 *
 * @param <U> 对象 ID 与用户 ID 的类型
 * @author wuxp
 * @date 2024-12-15 19:04
 */
public interface UserIsolationObject<U extends Serializable> extends IdObject<U> {

    /**
     * @return 对象所属的用户 ID，未绑定时为 {@code null}
     */
    U getUserId();

}
