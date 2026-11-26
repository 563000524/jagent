package com.fastagent.web.file.req;

/**
 * 文件动作的入参：只认路径。
 *
 * <p>路径来自事件流里的 {@code CUSTOM(file)} 事件（后端解析过的绝对路径），
 * 但前端仍可能被篡改，所以每个接口都会再校验一次它落在允许的根之内
 * （见 {@code FileController#resolve}）—— 传路径不等于放行任意文件。
 *
 * @param path       文件绝对路径
 * @param initialDir 另存为对话框的起始目录，可不传
 */
public record FileReq(String path, String initialDir) {
}
