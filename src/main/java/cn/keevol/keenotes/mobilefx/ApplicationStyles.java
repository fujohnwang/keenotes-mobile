package cn.keevol.keenotes.mobilefx;

import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.scene.Scene;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Scene styles are shared by JavaFX popups and owned dialogs. */
final class ApplicationStyles implements AutoCloseable {
    private final Scene scene;
    private final ThemeService themes = ThemeService.getInstance();
    private final SettingsService settings = SettingsService.getInstance();
    private final ChangeListener<Object> listener = (obs, before, after) -> Platform.runLater(this::apply);

    ApplicationStyles(Scene scene) {
        this.scene = scene;
        apply();
        themes.currentThemeProperty().addListener(listener);
        settings.noteFontFamilyProperty().addListener(listener);
    }

    private void apply() {
        String theme = themes.getCurrentTheme().getValue();
        String family = toCssFontFamily(settings.noteFontFamilyProperty().get());
        String css = ".root { -fx-font-family: " + family + "; }";
        String fontSheet = "data:text/css;base64," + Base64.getEncoder()
                .encodeToString(css.getBytes(StandardCharsets.UTF_8));
        scene.getStylesheets().setAll(
                getClass().getResource("/styles/common.css").toExternalForm(),
                getClass().getResource("/styles/" + theme + ".css").toExternalForm(),
                fontSheet);
    }

    static String toCssFontFamily(String fontFamily) {
        String safeFontFamily = (fontFamily == null || fontFamily.isBlank()) ? "System" : fontFamily;
        return "\"" + safeFontFamily
                .replace("\\", "\\\\")
                .replace("\"", "\\\"") + "\"";
    }

    @Override
    public void close() {
        themes.currentThemeProperty().removeListener(listener);
        settings.noteFontFamilyProperty().removeListener(listener);
    }
}
