package com.fastagent.service.external.jfx;

import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.control.Label;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.SVGPath;
import javafx.stage.Screen;
import javafx.stage.Stage;

import java.util.List;

/**
 * 自绘窗口标题栏。
 *
 * <p>为什么需要它：Windows 10 的标题栏颜色只能靠注册表全局强调色调整，
 * 而 {@code DWMWA_CAPTION_COLOR} 从 Windows 11 22000 才生效 —— 想在 Win10 上
 * 让标题栏跟界面的暖灰基调一致，只能把系统标题栏整个去掉（
 * {@code StageStyle.UNDECORATED}）自己画一条。
 *
 * <p>代价是原本由系统提供的窗口行为全部要自己实现：
 * <ul>
 *   <li>按住标题条拖动（最大化状态下拖出会自动还原，与资源管理器一致）</li>
 *   <li>双击标题条最大化 / 还原</li>
 *   <li>最小化 / 最大化 / 关闭三个按钮</li>
 *   <li>缩放手柄在 {@link WindowResizer} 里（需要整个 Scene 的鼠标事件）</li>
 * </ul>
 *
 * <p>配色直接对齐前端 {@code style.css} 的变量：底色 {@code --bg-sidebar}、
 * 分割线 {@code --border}、文字 {@code --text-2/3}，所以窗口边框和页面是同一个色系。
 */
public final class TitleBar extends HBox {

    /** 与 fast-agent-ui/src/style.css 的 :root 变量保持一致 */
    private static final String BG = "#f2efe9";
    private static final String LINE = "#e6e1d8";
    private static final String FG = "#5f5b53";
    /** --text-3：版本号这类次要文字 */
    private static final String FAINT = "#918b80";
    private static final String HOVER = "rgba(38,36,31,0.07)";
    private static final String DANGER = "#b4382f";

    private static final double HEIGHT = 36;

    private final Stage stage;
    /** 版本号，来自 pom（经 application.yml 的 fastagent.version 注入）；为空则不显示 */
    private final String version;

    private boolean maximized;
    private double restoreX, restoreY, restoreW, restoreH;
    private double dragOffsetX, dragOffsetY;
    /** pressed 置位、release 清零。MOUSE_DRAGGED 的 getButton() 不可靠，靠这个标记判断 */
    private boolean dragging;

    // 最大化 / 还原图标切换用
    private final SVGPath maxIcon = new SVGPath();

    public TitleBar(Stage stage, String version) {
        this.stage = stage;
        this.version = version == null ? "" : version.trim();

        setPrefHeight(HEIGHT);
        setMinHeight(HEIGHT);
        setMaxHeight(HEIGHT);
        setAlignment(Pos.CENTER_LEFT);
        // 底部 1px 分割线用 border 画，避免多一个节点影响拖拽命中
        setStyle("-fx-background-color: " + BG + ";"
                + " -fx-border-color: transparent transparent " + LINE + " transparent;"
                + " -fx-border-width: 0 0 1 0;");

        getChildren().addAll(brand(), spacer(), windowButton("min"), windowButton("max"), windowButton("close"));

        // 拖动与双击。按钮在各自的 handler 里 consume 掉按下事件，不会冒泡到这里
        setOnMousePressed(e -> {
            if (e.getButton() != MouseButton.PRIMARY) {
                return;
            }
            dragging = true;
            dragOffsetX = e.getScreenX() - stage.getX();
            dragOffsetY = e.getScreenY() - stage.getY();
        });
        setOnMouseDragged(this::onDrag);
        setOnMouseReleased(e -> dragging = false);
        setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2) {
                toggleMaximize();
            }
        });
    }

    /** 品牌标 + 标题。标是矢量画的（{@link BrandMark}），与页面里那份同一个图形 */
    private HBox brand() {
        HBox box = new HBox(8);
        box.setAlignment(Pos.CENTER_LEFT);
        box.setPadding(new javafx.geometry.Insets(0, 0, 0, 12));

        box.getChildren().add(BrandMark.of(16));

        Label title = new Label("JAgent");
        title.setStyle("-fx-text-fill: " + FG + "; -fx-font-size: 12.5px;"
                + " -fx-font-family: 'Microsoft YaHei UI', 'Segoe UI', sans-serif;");
        box.getChildren().add(title);

        if (!version.isEmpty()) {
            Label ver = new Label("v" + version);
            // 版本号是次要信息：更小的字号 + --text-3 的灰，别跟标题抢注意力
            ver.setStyle("-fx-text-fill: " + FAINT + "; -fx-font-size: 10.5px;"
                    + " -fx-font-family: 'Segoe UI', 'Microsoft YaHei UI', sans-serif;");
            HBox.setMargin(ver, new javafx.geometry.Insets(2, 0, 0, -2));
            box.getChildren().add(ver);
        }
        return box;
    }

    private Region spacer() {
        Region r = new Region();
        HBox.setHgrow(r, Priority.ALWAYS);
        return r;
    }

    /** kind: min / max / close */
    private StackPane windowButton(String kind) {
        StackPane btn = new StackPane();
        btn.setPrefSize(46, HEIGHT);
        btn.setMinSize(46, HEIGHT);
        btn.setMaxSize(46, HEIGHT);

        SVGPath icon = "max".equals(kind) ? maxIcon : new SVGPath();
        icon.setFill(Color.TRANSPARENT);
        icon.setStroke(Color.web(FG));
        icon.setStrokeWidth(1.0);
        switch (kind) {
            case "min" -> icon.setContent("M0,5 H10");
            case "max" -> icon.setContent("M0,0 H10 V10 H0 Z");
            default -> icon.setContent("M0,0 L10,10 M10,0 L0,10");
        }
        btn.getChildren().add(icon);

        String rest = "-fx-background-color: transparent;";
        String hover = "close".equals(kind)
                ? "-fx-background-color: " + DANGER + ";"
                : "-fx-background-color: " + HOVER + ";";

        btn.setStyle(rest);
        btn.setOnMouseEntered(e -> {
            btn.setStyle(hover);
            if ("close".equals(kind)) {
                icon.setStroke(Color.WHITE);
            }
        });
        btn.setOnMouseExited(e -> {
            btn.setStyle(rest);
            icon.setStroke(Color.web(FG));
        });

        btn.setOnMousePressed(e -> {
            // 不让按下事件冒泡到标题条，否则点按钮会顺带拖动窗口
            if ("max".equals(kind)) {
                e.consume(); // 交给下面的 clicked 处理，避免 pressed 里就切换引起抖动
            } else {
                e.consume();
                if ("min".equals(kind)) {
                    stage.setIconified(true);
                } else {
                    stage.close();
                }
            }
        });
        btn.setOnMouseClicked(e -> {
            if ("max".equals(kind) && e.getButton() == MouseButton.PRIMARY) {
                e.consume();
                toggleMaximize();
            }
        });
        return btn;
    }

    private void onDrag(MouseEvent e) {
        if (!dragging) {
            return;
        }
        if (maximized) {
            // 从最大化状态拖出：还原成原来的尺寸，并让窗口跟着鼠标走，
            // 水平位置按「鼠标在标题条上的相对比例」落位，手感跟资源管理器一致
            double ratio = stage.getWidth() <= 0 ? 0.5 : (e.getScreenX() - stage.getX()) / stage.getWidth();
            maximized = false;
            stage.setWidth(restoreW);
            stage.setHeight(restoreH);
            stage.setX(e.getScreenX() - restoreW * ratio);
            stage.setY(Math.max(0, e.getScreenY() - HEIGHT / 2));
            updateMaxIcon();
            dragOffsetX = e.getScreenX() - stage.getX();
            dragOffsetY = e.getScreenY() - stage.getY();
            return;
        }
        stage.setX(e.getScreenX() - dragOffsetX);
        stage.setY(e.getScreenY() - dragOffsetY);
    }

    /**
     * 最大化 / 还原。
     *
     * <p>这里不用 {@code stage.setMaximized(true)}：UNDECORATED 窗口在 Windows 上
     * 最大化会盖住任务栏，所以自己按屏幕的可视区域（去掉任务栏）铺开。
     */
    public void toggleMaximize() {
        if (!maximized) {
            Rectangle2D vb = visualBoundsOfCurrentScreen();
            restoreX = stage.getX();
            restoreY = stage.getY();
            restoreW = stage.getWidth();
            restoreH = stage.getHeight();
            stage.setX(vb.getMinX());
            stage.setY(vb.getMinY());
            stage.setWidth(vb.getWidth());
            stage.setHeight(vb.getHeight());
            maximized = true;
        } else {
            stage.setX(restoreX);
            stage.setY(restoreY);
            stage.setWidth(restoreW);
            stage.setHeight(restoreH);
            maximized = false;
        }
        updateMaxIcon();
    }

    public boolean isCustomMaximized() {
        return maximized;
    }

    private void updateMaxIcon() {
        // 最大化后图标变成「两个叠在一起的方框」
        maxIcon.setContent(maximized ? "M2,0 H10 V8 M0,2 H8 V10 H0 Z" : "M0,0 H10 V10 H0 Z");
    }

    private Rectangle2D visualBoundsOfCurrentScreen() {
        List<Screen> screens = Screen.getScreensForRectangle(
                stage.getX(), stage.getY(),
                Math.max(1, stage.getWidth()), Math.max(1, stage.getHeight()));
        Screen screen = screens.isEmpty() ? Screen.getPrimary() : screens.get(0);
        return screen.getVisualBounds();
    }
}
