package cn.keevol.keenotes.mobilefx;

import javafx.event.EventHandler;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Window;
import javafx.stage.WindowEvent;

/** Reuse the existing macOS window and Scene for modal content. */
final class ModalHost extends StackPane {
    private final Node desktop;
    private final EventHandler<WindowEvent> hidden = event -> dismiss();
    private Window owner;
    private StackPane overlay;
    private Node previousFocus;
    private Runnable cleanup;

    ModalHost(Node desktop) {
        super(desktop);
        this.desktop = desktop;
    }

    void present(Region content, Runnable onDismiss) {
        if (overlay != null || desktop.isDisabled()) {
            onDismiss.run();
            return;
        }
        owner = getScene().getWindow();
        previousFocus = getScene().getFocusOwner();
        cleanup = onDismiss;
        overlay = new StackPane(content);
        overlay.setPadding(new Insets(16));
        overlay.setStyle("-fx-background-color: rgba(0,0,0,0.45);");
        overlay.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ESCAPE ||
                    (event.isShortcutDown() && event.getCode() == KeyCode.W)) {
                event.consume();
                dismiss();
            }
        });
        desktop.setDisable(true);
        getChildren().add(overlay);
        owner.addEventHandler(WindowEvent.WINDOW_HIDDEN, hidden);
        content.requestFocus();
    }

    void dismiss() {
        if (overlay == null) return;
        owner.removeEventHandler(WindowEvent.WINDOW_HIDDEN, hidden);
        owner = null;
        getChildren().remove(overlay);
        overlay = null;
        desktop.setDisable(false);
        if (previousFocus != null && previousFocus.getScene() == getScene()) previousFocus.requestFocus();
        previousFocus = null;
        Runnable action = cleanup;
        cleanup = null;
        action.run();
    }
}
