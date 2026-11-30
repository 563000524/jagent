package com.fastagent.service.external.jfx;

import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.SnapshotParameters;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.SVGPath;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import javafx.scene.transform.Scale;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 品牌标：圆角渐变（陶土色）方块 + 白色 J。
 *
 * <p>与前端 {@code components/BrandMark.vue} 是同一份图形（同一个 viewBox、
 * 同一条 J 路径、同一组渐变色），保证窗口标题条和页面里的标识完全一致。
 *
 * <p>之所以在代码里画而不是用 {@code icon.png}：那张位图是旧的蓝色标，
 * 和界面的暖陶土色系冲突；矢量画的任意尺寸都清晰，改色也只动这里的两个色值。
 */
public final class BrandMark {

    /** SVG viewBox 边长，所有坐标都按这个尺寸写，最后整体缩放 */
    private static final double VIEW = 32;

    private static final String GRAD_FROM = "#c06a3f";
    private static final String GRAD_TO = "#8f3d1c";

    private BrandMark() {
    }

    /**
     * 图形节点，边长 {@code size} px。
     *
     * <p>内部走 snapshot + ImageView 而不是直接放 {@code Group}：Group 套 {@code Scale} 之后
     * 父容器仍按缩放前的 layoutBounds 布局，居中会偏掉半格（实测往左上偏 8px）。
     * ImageView 的尺寸是确定的，居中不会跑偏。
     */
    public static StackPane of(double size) {
        ImageView iv = new ImageView(image(size * 2));
        iv.setFitWidth(size);
        iv.setFitHeight(size);
        iv.setPreserveRatio(true);
        iv.setSmooth(true);

        StackPane holder = new StackPane(iv);
        holder.setMinSize(size, size);
        holder.setPrefSize(size, size);
        holder.setMaxSize(size, size);
        return holder;
    }

    /**
     * 渲染成位图，供 {@code stage.getIcons()} 与 {@link #of(double)} 使用。
     *
     * <p>三点都不能省：
     * <ol>
     *   <li>snapshot 前必须挂一个临时 Scene，否则节点没走过布局，拿到空白图；</li>
     *   <li><b>不能直接把 snapshot 的 WritableImage 塞进 getIcons()</b> —— JavaFX 在 Windows 上
     *       处理不了这种"非加载而来"的图，任务栏会静默回落到 java.exe 的咖啡杯图标。
     *       所以再编码成 PNG 字节流、用 {@code new Image(InputStream)} 重新构造一份；</li>
     *   <li>不要用 {@code SnapshotParameters.setViewport} 裁剪 —— 它按节点**局部**坐标解释，
     *       而这里坐标已经被 Scale 放大过，容易只截到一角。直接取快照的实际尺寸最稳。</li>
     * </ol>
     */
    public static Image image(double size) {
        Group g = art();
        g.getTransforms().add(new Scale(size / VIEW, size / VIEW));
        new Scene(g);

        SnapshotParameters params = new SnapshotParameters();
        params.setFill(Color.TRANSPARENT);
        WritableImage shot = g.snapshot(params, null);

        int w = Math.max(1, (int) Math.round(shot.getWidth()));
        int h = Math.max(1, (int) Math.round(shot.getHeight()));
        BufferedImage buffered = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        PixelReader reader = shot.getPixelReader();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                buffered.setRGB(x, y, reader.getArgb(x, y));
            }
        }

        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(buffered, "png", out);
            return new Image(new ByteArrayInputStream(out.toByteArray()));
        } catch (IOException e) {
            // 编码失败不影响主流程，退回原始快照（顶多是任务栏图标不生效）
            return shot;
        }
    }

    private static Group art() {
        Rectangle bg = new Rectangle(VIEW, VIEW);
        // 前端是 rx=9.5（viewBox 32），JavaFX 的 arcWidth/arcHeight 是直径，所以要乘 2
        bg.setArcWidth(19);
        bg.setArcHeight(19);
        bg.setFill(new LinearGradient(0, 0, 1, 1, true, CycleMethod.NO_CYCLE,
                new Stop(0, Color.web(GRAD_FROM)),
                new Stop(1, Color.web(GRAD_TO))));

        SVGPath j = new SVGPath();
        j.setContent("M9.6 15.8C9.6 20.7 12.2 23.5 15.6 23.5C18.9 23.5 21.2 21.1 21.2 17L21.2 8.5");
        j.setFill(null);
        j.setStroke(Color.WHITE);
        j.setStrokeWidth(3.2);
        j.setStrokeLineCap(StrokeLineCap.ROUND);
        j.setStrokeLineJoin(StrokeLineJoin.ROUND);

        return new Group(bg, j);
    }
}
