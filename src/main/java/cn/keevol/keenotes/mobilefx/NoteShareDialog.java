package cn.keevol.keenotes.mobilefx;

import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.stage.Modality;
import javafx.stage.Screen;
import javafx.stage.Window;

public class NoteShareDialog extends Dialog<Void> {
    private static final double WIDTH = 560;

    static void open(Window owner, LocalCacheService.NoteData note) {
        if (owner != null && owner.getScene().getRoot() instanceof ModalHost host) {
            var pane = new NoteSharePane(note, host::dismiss);
            pane.setMaxSize(WIDTH, screenBounds(owner).getHeight() * 0.8);
            host.present(pane, pane::dispose);
        } else {
            new NoteShareDialog(owner, note).show();
        }
    }

    public NoteShareDialog(Window owner, LocalCacheService.NoteData noteData) {
        if (owner != null) {
            initOwner(owner);
            initModality(Modality.WINDOW_MODAL);
        }
        setTitle("Share Note");
        configureDialogCloseBehavior();
        var pane = new NoteSharePane(noteData, this::close);
        getDialogPane().setContent(pane);
        getDialogPane().setPrefWidth(WIDTH);
        getDialogPane().setMinHeight(0);
        getDialogPane().setStyle("-fx-background-color: transparent; -fx-padding: 0;");
        setOnShowing(event -> getDialogPane().setPrefHeight(screenBounds(owner).getHeight() * 0.8));
        setOnShown(event -> {
            Rectangle2D bounds = screenBounds(owner);
            setHeight(bounds.getHeight() * 0.8);
            setY(bounds.getMinY() + (bounds.getHeight() - getHeight()) / 2);
        });
        setOnHidden(event -> pane.dispose());
    }

    private static Rectangle2D screenBounds(Window owner) {
        if (owner == null) return Screen.getPrimary().getVisualBounds();
        return Screen.getScreensForRectangle(
                        owner.getX() + owner.getWidth() / 2,
                        owner.getY() + owner.getHeight() / 2, 1, 1)
                .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
    }

    private void configureDialogCloseBehavior() {
        ButtonType closeType = new ButtonType("Close", ButtonBar.ButtonData.CANCEL_CLOSE);
        getDialogPane().getButtonTypes().add(closeType);
        Node dialogCloseButton = getDialogPane().lookupButton(closeType);
        if (dialogCloseButton != null) {
            dialogCloseButton.setVisible(false);
            dialogCloseButton.setManaged(false);
        }
    }
}
