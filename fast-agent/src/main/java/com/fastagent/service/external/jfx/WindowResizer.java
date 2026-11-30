package com.fastagent.service.external.jfx;

import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Background;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.stage.Stage;

import java.util.function.BooleanSupplier;

/**
 * 无边框窗口的缩放手柄。
 *
 * <p>{@code StageStyle.UNDECORATED} 把系统的 WS_THICKFRAME 一起去掉了，
 * 窗口边缘的拖动缩放能力也跟着消失 —— 这里用「覆盖层 + 透明 Region」补回来。
 *
 * <p>两个必须注意的点（踩过）：
 * <ul>
 *   <li>覆盖层必须叠在 WebView **之上**，否则内嵌页面会把边缘的鼠标全吃掉；
 *       因此手柄挂在一个包住 WebView 的 {@link StackPane} 里。</li>
 *   <li>Region 默认 {@code pickOnBounds=false}，没有内容就收不到鼠标。
 *       这里给它铺一层透明背景，既命中又不影响观感。</li>
 * </ul>
 *
 * <p>尺寸计算一律用**屏幕坐标**增量，不用 Scene 内坐标：缩放过程中 Scene 自身
 * 也在变大变小，局部坐标会跟着漂。
 */
final class WindowResizer {

    /** 手柄厚度。太小拖不准，太大会挡住页面边缘的滚动条 */
    private static final double EDGE = 4;
    /** 角落手柄做得比边条宽一点，方便斜向拖拽 */
    private static final double CORNER = 10;

    private final Stage stage;
    private final BooleanSupplier maximized;

    private int dirX, dirY;
    private boolean resizing;
    private double pressScreenX, pressScreenY;
    private double x0, y0, w0, h0;

    private WindowResizer(Stage stage, BooleanSupplier maximized) {
        this.stage = stage;
        this.maximized = maximized;
    }

    /**
     * @param overlay 包住 WebView 的 StackPane，手柄会加在它上面
     */
    static void install(Stage stage, StackPane overlay, BooleanSupplier maximized) {
        new WindowResizer(stage, maximized).attach(overlay);
    }

    private void attach(StackPane overlay) {
        // 上边留给自绘标题条（它本身可拖动）；这里补左右下三边 + 下方两个角
        overlay.getChildren().addAll(
                handle(-1, 0), handle(1, 0), handle(0, 1),
                handle(-1, 1), handle(1, 1));
    }

    private Region handle(int dx, int dy) {
        Region h = new Region();
        h.setPickOnBounds(true);
        // 有背景才命中；颜色全透明，肉眼看不见
        h.setBackground(new Background(new BackgroundFill(Color.TRANSPARENT, null, null)));
        h.setCursor(cursorOf(dx, dy));

        boolean corner = dx != 0 && dy != 0;
        if (corner) {
            h.setPrefSize(CORNER, CORNER);
            h.setMinSize(CORNER, CORNER);
            h.setMaxSize(CORNER, CORNER);
            StackPane.setAlignment(h, posOf(dx, dy));
        } else if (dy > 0) {
            // 下边：横向铺满
            h.setPrefHeight(EDGE);
            h.setMinHeight(EDGE);
            h.setMaxHeight(EDGE);
            h.setMaxWidth(Double.MAX_VALUE);
            StackPane.setAlignment(h, Pos.BOTTOM_CENTER);
        } else {
            // 左右边：竖向铺满
            h.setPrefWidth(EDGE);
            h.setMinWidth(EDGE);
            h.setMaxWidth(EDGE);
            h.setMaxHeight(Double.MAX_VALUE);
            StackPane.setAlignment(h, dx < 0 ? Pos.CENTER_LEFT : Pos.CENTER_RIGHT);
        }

        h.setOnMousePressed(e -> onPress(e, dx, dy));
        h.setOnMouseDragged(this::onDrag);
        h.setOnMouseReleased(e -> resizing = false);
        return h;
    }

    private void onPress(MouseEvent e, int dx, int dy) {
        if (e.getButton() != MouseButton.PRIMARY || maximized.getAsBoolean()) {
            return;
        }
        dirX = dx;
        dirY = dy;
        resizing = true;
        pressScreenX = e.getScreenX();
        pressScreenY = e.getScreenY();
        x0 = stage.getX();
        y0 = stage.getY();
        w0 = stage.getWidth();
        h0 = stage.getHeight();
        // 吃掉事件，别让下面的 WebView 拿到这次按下（否则拖动会变成文字选择）
        e.consume();
    }

    private void onDrag(MouseEvent e) {
        if (!resizing) {
            return;
        }
        double dx = e.getScreenX() - pressScreenX;
        double dy = e.getScreenY() - pressScreenY;

        // 下限取 stage 上声明的 minWidth/minHeight，缩到边界就停住而不抖
        double minW = stage.getMinWidth() > 0 ? stage.getMinWidth() : 400;
        double minH = stage.getMinHeight() > 0 ? stage.getMinHeight() : 300;

        double nx = x0, ny = y0, nw = w0, nh = h0;
        if (dirX < 0) {
            nw = Math.max(minW, w0 - dx);
            // 左边界固定：宽度收了多少，x 就往右补多少
            nx = x0 + (w0 - nw);
        } else if (dirX > 0) {
            nw = Math.max(minW, w0 + dx);
        }
        if (dirY > 0) {
            nh = Math.max(minH, h0 + dy);
        }
        stage.setX(nx);
        stage.setY(ny);
        stage.setWidth(nw);
        stage.setHeight(nh);
        e.consume();
    }

    private static Pos posOf(int dx, int dy) {
        if (dx < 0 && dy < 0) {
            return Pos.TOP_LEFT;
        }
        if (dx > 0 && dy < 0) {
            return Pos.TOP_RIGHT;
        }
        if (dx < 0) {
            return Pos.BOTTOM_LEFT;
        }
        return Pos.BOTTOM_RIGHT;
    }

    private static Cursor cursorOf(int dx, int dy) {
        if (dx < 0 && dy < 0) {
            return Cursor.NW_RESIZE;
        }
        if (dx > 0 && dy < 0) {
            return Cursor.NE_RESIZE;
        }
        if (dx < 0 && dy > 0) {
            return Cursor.SW_RESIZE;
        }
        if (dx > 0 && dy > 0) {
            return Cursor.SE_RESIZE;
        }
        if (dx < 0) {
            return Cursor.W_RESIZE;
        }
        if (dx > 0) {
            return Cursor.E_RESIZE;
        }
        return dy > 0 ? Cursor.S_RESIZE : Cursor.N_RESIZE;
    }
}
