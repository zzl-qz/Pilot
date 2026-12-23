package com.pilot.server.model;

/**
 * 网页搜索来源偏好接口：判断当前是否优先使用 Pilot 自配置搜索而非模型服务端原生搜索。
 */
@FunctionalInterface
public interface SearchPreference {

    boolean preferPilotSearch();
}
