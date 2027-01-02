package cn.keevol.keenotes.utils.javafx;

import javafx.animation.FadeTransition;
import javafx.animation.SequentialTransition;
import javafx.scene.Node;
import javafx.scene.control.Control;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.util.Duration;

public class JFX {

    private static final Object VIEWPORT_CACHE_DISABLED_KEY = new Object();

    /**
     * Disables JavaFX ScrollPaneSkin's default offscreen bitmap caching on the internal
     * {@code .viewport} StackPane. Without this, every ScrollPane and TextArea (including
     * non-scrolling NoteCardView TextAreas) allocates multi-megabyte Metal render-target
     * textures for every distinct width/height combination.
     */
    public static void disableScrollViewportCache(Control control) {
        if (control == null) return;
        if (control instanceof ScrollPane scrollPane) {
            if (scrollPane.getProperties().putIfAbsent(VIEWPORT_CACHE_DISABLED_KEY, Boolean.TRUE) != null) {
                clearViewportCache(scrollPane);
                return;
            }
            if (scrollPane.getSkin() != null) {
                clearViewportCache(scrollPane);
            }
            scrollPane.skinProperty().addListener((obs, oldSkin, newSkin) -> {
                if (newSkin != null) {
                    clearViewportCache(scrollPane);
                }
            });
        } else if (control instanceof TextArea textArea) {
            if (textArea.getProperties().putIfAbsent(VIEWPORT_CACHE_DISABLED_KEY, Boolean.TRUE) != null) {
                wireTextAreaScrollPanes(textArea);
                return;
            }
            if (textArea.getSkin() != null) {
                wireTextAreaScrollPanes(textArea);
            }
            textArea.skinProperty().addListener((obs, oldSkin, newSkin) -> {
                if (newSkin != null) {
                    wireTextAreaScrollPanes(textArea);
                }
            });
        }
    }

    private static void wireTextAreaScrollPanes(TextArea textArea) {
        for (Node child : textArea.getChildrenUnmodifiable()) {
            if (child instanceof ScrollPane scrollPane) {
                disableScrollViewportCache(scrollPane);
            }
        }
    }

    private static void clearViewportCache(ScrollPane scrollPane) {
        for (Node child : scrollPane.getChildrenUnmodifiable()) {
            if (child.getStyleClass().contains("viewport") && child.isCache()) {
                child.setCache(false);
            }
        }
    }

    // 常見的「提示訊息出現幾秒後自動淡出」寫法
    public static void showMessage(Label messageLabel, String text) {
        messageLabel.setText(text);
        messageLabel.setOpacity(0.0);

        FadeTransition fadeIn = new FadeTransition(Duration.millis(800), messageLabel);
        fadeIn.setFromValue(0.0);
        fadeIn.setToValue(1.0);

        FadeTransition fadeOut = new FadeTransition(Duration.millis(800), messageLabel);
        fadeOut.setFromValue(1.0);
        fadeOut.setToValue(0.0);
        fadeOut.setDelay(Duration.seconds(1));  // 停留3秒後才淡出

        // 串接動畫
        SequentialTransition sequence = new SequentialTransition(fadeIn, fadeOut);
        sequence.setOnFinished(e -> messageLabel.setText("")); // 可選：清空文字

        sequence.play();
    }

}
