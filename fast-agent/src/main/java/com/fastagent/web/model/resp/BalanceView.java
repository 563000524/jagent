package com.fastagent.web.model.resp;

/**
 * 账户余额查询结果。
 *
 * <p>字段名对前端保持扁平：{@code ok} 为 false 时前端不显示余额（只在 title 里给出原因），
 * 金额一律用字符串透传 —— 服务商返回的就是 {@code "110.00"} 这种定点字符串，
 * 转成 double 再格式化会引入精度和千分位问题，没有意义。
 */
public class BalanceView {

    /** 接口调通并解析成功 */
    private boolean ok;
    /** 余额是否足以发起调用（服务商的 is_available） */
    private boolean available;
    /** CNY / USD */
    private String currency;
    /** 总余额 = 赠送 + 充值 */
    private String total;
    private String granted;
    private String toppedUp;
    /** ok=false 时的原因，直接可展示 */
    private String message;

    public static BalanceView fail(String message) {
        BalanceView v = new BalanceView();
        v.ok = false;
        v.message = message;
        return v;
    }

    public static BalanceView of(boolean available, String currency, String total, String granted, String toppedUp) {
        BalanceView v = new BalanceView();
        v.ok = true;
        v.available = available;
        v.currency = currency;
        v.total = total;
        v.granted = granted;
        v.toppedUp = toppedUp;
        return v;
    }

    public boolean isOk() {
        return ok;
    }

    public void setOk(boolean ok) {
        this.ok = ok;
    }

    public boolean isAvailable() {
        return available;
    }

    public void setAvailable(boolean available) {
        this.available = available;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getTotal() {
        return total;
    }

    public void setTotal(String total) {
        this.total = total;
    }

    public String getGranted() {
        return granted;
    }

    public void setGranted(String granted) {
        this.granted = granted;
    }

    public String getToppedUp() {
        return toppedUp;
    }

    public void setToppedUp(String toppedUp) {
        this.toppedUp = toppedUp;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}
