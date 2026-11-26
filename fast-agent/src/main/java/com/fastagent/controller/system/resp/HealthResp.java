package com.fastagent.controller.system.resp;

/** 探活响应：只带进程级路径，按用户的数据路径见 /api/global/paths。 */
public record HealthResp(String status, String version, String baseDir,
                         String logPath, String logDir, String exeDir) {
}
