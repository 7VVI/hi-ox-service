package com.hiox.server.api.vo;

import java.util.List;

/**
 * 图谱页本体信息 VO：图谱/Wiki 开关、Neo4j 健康与库级本体定义。
 */
public record GraphOntologyVO(
        /** 是否已开启知识图谱（库级开关） */
        boolean graphEnabled,
        /** 是否已开启 Wiki 百科（库级开关） */
        boolean wikiEnabled,
        /** Neo4j 是否连接可用 */
        boolean neo4jAvailable,
        /** 当前是否使用内置默认本体（库未配置过本体） */
        boolean isDefault,
        /** 本体定义（实体类型/关系类型清单） */
        Def ontology) {

    /**
     * 本体定义。
     */
    public record Def(
            /** 实体类型清单（空 = 自由抽取） */
            List<EntityTypeVO> entityTypes,
            /** 关系类型清单（空 = 自由抽取） */
            List<RelationTypeVO> relationTypes) {
    }

    /**
     * 实体类型定义。
     */
    public record EntityTypeVO(
            /** 类型名（如：产品） */
            String name,
            /** 类型描述（抽取时帮助模型判断归类） */
            String description,
            /** 该类型实体的属性定义 */
            List<PropertyVO> properties) {
    }

    /**
     * 实体属性定义。
     */
    public record PropertyVO(
            /** 属性名 */
            String name,
            /** 属性描述 */
            String description) {
    }

    /**
     * 关系类型定义。
     */
    public record RelationTypeVO(
            /** 关系名（如：包含） */
            String name,
            /** 关系描述 */
            String description,
            /** 允许的源头实体类型（空 = 不限） */
            String source,
            /** 允许的目标实体类型（空 = 不限） */
            String target) {
    }
}
