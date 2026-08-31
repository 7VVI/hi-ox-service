package com.hiox.common.spi;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 插件能力声明。一个插件类可实现并声明多个扩展点；
 * priority 数字越小越优先；channel 支持按接入渠道隔离生效（"web"/"wechat"/"*"）。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Capability {

    Class<? extends ExtensionPoint>[] value();

    int priority() default 100;

    String channel() default "*";
}
