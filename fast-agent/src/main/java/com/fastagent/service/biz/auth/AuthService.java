package com.fastagent.service.biz.auth;

import com.fastagent.config.auth.FileSaTokenDao;
import com.fastagent.service.biz.auth.resp.LoginResult;

import cn.dev33.satoken.stp.SaLoginModel;
import cn.dev33.satoken.stp.StpUtil;
import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fastagent.util.ApiException;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 登录校验与 Sa-Token 会话签发。
 *
 * <p>账号仍然写死在 {@link #ACCOUNTS}（开发阶段），但令牌不再自己维护：
 * 签发、校验、活跃续期、登出全部交给 Sa-Token；令牌存盘见 {@link FileSaTokenDao}。
 */
@Service
public class AuthService {

    /** 写死的默认账号。如需多人，在此追加即可（后续应替换为数据库）。 */
    private static final Map<String, String> ACCOUNTS = Map.of(
            "admin", "123456");

    /** 普通登录：连续 1 天无请求即失效 */
    private static final long ACTIVE_TIMEOUT_NORMAL = 24 * 60 * 60L;
    /** 勾选「30天免登录」：连续 30 天无请求才失效 */
    private static final long ACTIVE_TIMEOUT_REMEMBER = 30 * 24 * 60 * 60L;

    public LoginResult login(String username, String password, boolean rememberMe) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new ApiException(400, "用户名和密码不能为空");
        }
        String user = username.trim();
        String expect = ACCOUNTS.get(user);
        if (expect == null || !expect.equals(password)) {
            AppLog.warn("登录失败: user=%s", user);
            throw new ApiException(401, "用户名或密码错误");
        }

        // timeout=-1：不设绝对寿命；活跃超时由每次请求自动续期（application.yml 的 auto-renew）。
        // 时长按本次登录决定是否「30天免登录」，走 dynamic-active-timeout 生效。
        StpUtil.login(user, new SaLoginModel()
                .setTimeout(-1)
                .setActiveTimeout(rememberMe ? ACTIVE_TIMEOUT_REMEMBER : ACTIVE_TIMEOUT_NORMAL)
                .setIsLastingCookie(rememberMe)
                .setExtra("rememberMe", rememberMe));

        String token = StpUtil.getTokenValue();
        // 登录成功即建齐该用户的数据目录（~/.jagent/<userId>/）。
        // 不能让「目录何时出现」取决于用户先点了哪个页面 —— 用户随时可能直接去
        // 「配置中心」或文件管理器里找它。启动时建不了是因为那时还不知道谁登录。
        UserPaths.of(user).ensureLayout();
        // 日志按用户、按天归档：启动阶段的日志在这里一并写进该用户当天的文件
        AppLog.useUser(user);
        AppLog.info("登录成功: user=%s token=%s… 免登录=%s 数据目录=%s",
                user, token.substring(0, Math.min(8, token.length())), rememberMe, UserPaths.of(user).root());
        return new LoginResult(token, user);
    }

    public void logout() {
        StpUtil.logout();
    }
}
