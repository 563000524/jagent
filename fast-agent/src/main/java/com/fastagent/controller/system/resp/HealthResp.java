package com.fastagent.controller.system.resp;

/** 探活响应：免鉴权，只带进程级路径；按用户的数据路径不在这里。 */
public record HealthResp(String status, String version, String baseDir, String exeDir) {
}
