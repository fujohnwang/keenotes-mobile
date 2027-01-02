package cn.keevol.keenotes.mobilefx;

import javafx.animation.FadeTransition;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.*;
import javafx.scene.shape.SVGPath;
import javafx.scene.text.Text;
import javafx.util.Duration;

import java.util.function.Consumer;

/**
 * Modern note input panel with integrated send button
 * Features a unified design with button and status embedded in the input area
 */
public class NoteInputPanel extends VBox {
    
    private final TextArea noteInput;
    private final Button sendButton;
    private final Label statusLabel;
    private final VBox inputContainer;
    private final Consumer<String> onSendNote;
    private final Text textMeasure; // For auto-expand height calculation
    
    // Dots animation
    private PauseTransition dotsAnimation;
    private String baseStatusText;
    
    public NoteInputPanel(Consumer<String> onSendNote) {
        this.onSendNote = onSendNote;
        
        getStyleClass().add("note-input-panel");
        setSpacing(0); // Remove internal spacing
        setPadding(new Insets(16, 16, 16, 16)); // Uniform padding on all sides
        
        // Create the unified input container (VBox for flat layout)
        inputContainer = new VBox();
        inputContainer.getStyleClass().add("unified-input-container");
        // Remove fixed height constraints to allow auto-expansion
        
        // Note input area (auto-expanding)
        noteInput = new TextArea();
        cn.keevol.keenotes.utils.javafx.JFX.disableScrollViewportCache(noteInput);
        noteInput.setPromptText("Write your note here...\nAll content will be encrypted before leaving your device.");
        noteInput.getStyleClass().add("unified-note-input");
        noteInput.setWrapText(true);
        noteInput.setMinHeight(100);
        noteInput.setPrefHeight(100);
        noteInput.setMaxHeight(Double.MAX_VALUE); // Allow unlimited expansion
        noteInput.setMaxWidth(Double.MAX_VALUE); // Allow full width
        
        // Disable scrollbars via style
        noteInput.setStyle(noteInput.getStyle() + 
            "-fx-background-color: transparent; " +
            "-fx-control-inner-background: transparent;");
        
        // Create hidden Text node for accurate height measurement
        textMeasure = new Text();
        textMeasure.fontProperty().bind(noteInput.fontProperty());
        textMeasure.setWrappingWidth(500); // Will be updated based on actual width
        textMeasure.textProperty().bind(noteInput.textProperty());
        
        // Bind TextArea height to Text measurement (with guard to avoid redundant layout requests)
        textMeasure.layoutBoundsProperty().addListener((obs, oldBounds, newBounds) -> {
            double textHeight = newBounds.getHeight();
            double padding = 30; // Account for TextArea internal padding
            double minHeight = 100;
            double maxHeight = 400; // Limit max height
            double height = Math.max(minHeight, Math.min(maxHeight, textHeight + padding));
            if (Math.abs(noteInput.getPrefHeight() - height) > 0.5) {
                noteInput.setPrefHeight(height);
                noteInput.setMinHeight(height);
            }
        });
        
        // Update wrapping width when TextArea width changes (with guard to avoid redundant layout)
        noteInput.widthProperty().addListener((obs, oldWidth, newWidth) -> {
            if (newWidth.doubleValue() > 24) { // Account for TextArea padding
                double wrappingWidth = newWidth.doubleValue() - 24;
                if (Math.abs(textMeasure.getWrappingWidth() - wrappingWidth) > 0.5) {
                    textMeasure.setWrappingWidth(wrappingWidth);
                }
            }
        });
        
        // Initial setup
        javafx.application.Platform.runLater(() -> {
            if (noteInput.getWidth() > 24) {
                textMeasure.setWrappingWidth(noteInput.getWidth() - 24);
            }
        });

        // Hide scrollbars once after first layout (scrollbar nodes need layout pass to exist)
        noteInput.layoutBoundsProperty().addListener(new javafx.beans.value.ChangeListener<javafx.geometry.Bounds>() {
            @Override
            public void changed(javafx.beans.value.ObservableValue<? extends javafx.geometry.Bounds> obs,
                                javafx.geometry.Bounds oldVal, javafx.geometry.Bounds newVal) {
                hideScrollBars();
                noteInput.layoutBoundsProperty().removeListener(this);
            }
        });
        
        // Add keyboard shortcut handler for Send
        noteInput.setOnKeyPressed(event -> {
            String sendShortcut = SettingsService.getInstance().getSendShortcut();
            if (matchesShortcut(event, sendShortcut)) {
                event.consume(); // Prevent default behavior (like newline)
                if (!noteInput.getText().trim().isEmpty()) {
                    handleSend();
                }
            }
        });
        
        // Send button with icon (embedded in bottom-right corner)
        sendButton = new Button("Keep it");
        sendButton.getStyleClass().addAll("unified-send-button");
        
        // Create paper plane icon (Telegram-style send icon)
        SVGPath sendIcon = new SVGPath();
        // Paper plane path - pointing to upper right
        sendIcon.setContent("M2 21 L23 12 L2 3 L2 10 L17 12 L2 14 Z");
        sendIcon.getStyleClass().add("send-icon");
        sendIcon.setRotate(-30); // Rotate -30 degrees (counter-clockwise) to point upper-right
        // Adjust position to visually center the rotated icon
        sendIcon.setTranslateX(1);
        sendIcon.setTranslateY(-1);
        sendButton.setGraphic(sendIcon);
        sendButton.setContentDisplay(javafx.scene.control.ContentDisplay.LEFT); // Icon on left, text on right
        
        sendButton.setOnAction(e -> handleSend());
        sendButton.disableProperty().bind(noteInput.textProperty().isEmpty());
        
        // Spacer to push send button to the right
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        
        // Status label (for send status messages)
        statusLabel = new Label();
        statusLabel.getStyleClass().add("unified-status-label");
        statusLabel.setWrapText(true);
        statusLabel.setVisible(false);
        statusLabel.setMaxWidth(Double.MAX_VALUE);
        
        // Bottom control bar (flat layout)
        HBox controlBar = new HBox(12);
        controlBar.setAlignment(Pos.CENTER);
        controlBar.setPadding(new Insets(8, 12, 8, 12));
        controlBar.getChildren().addAll(spacer, statusLabel, sendButton);
        
        // Assemble container
        VBox.setVgrow(noteInput, Priority.ALWAYS);
        HBox.setHgrow(noteInput, Priority.ALWAYS); // Allow TextArea to expand horizontally
        inputContainer.getChildren().addAll(noteInput, controlBar);
        
        getChildren().add(inputContainer);
        // Allow container to grow with content
        VBox.setVgrow(inputContainer, Priority.ALWAYS);
        

    }
    
    /**
     * Hide scrollbars from TextArea (called once after skin is loaded)
     */
    private void hideScrollBars() {
        javafx.scene.Node vbar = noteInput.lookup(".scroll-bar:vertical");
        javafx.scene.Node hbar = noteInput.lookup(".scroll-bar:horizontal");
        if (vbar != null) {
            vbar.setVisible(false);
            vbar.setManaged(false);
        }
        if (hbar != null) {
            hbar.setVisible(false);
            hbar.setManaged(false);
        }
    }

    private void handleSend() {
        String content = noteInput.getText().trim();
        if (!content.isEmpty() && onSendNote != null) {
            onSendNote.accept(content);
        }
    }
    
    /**
     * Clear the input field
     */
    public void clearInput() {
        noteInput.clear();
    }

    /**
     * Whether the input area currently contains user draft text.
     */
    public boolean hasDraftText() {
        return !noteInput.getText().trim().isEmpty();
    }

    /**
     * Replace the current draft with the supplied content and place the caret at the end.
     */
    public void replaceDraftText(String content) {
        noteInput.setText(content == null ? "" : content);
        noteInput.positionCaret(noteInput.getLength());
        noteInput.requestFocus();
    }
    
    /**
     * Show status message with fade-in animation (centered in input container)
     * If not an error, shows animated dots
     */
    public void showStatus(String message, boolean isError) {
        stopDotsAnimation();
        
        statusLabel.setText(message);
        statusLabel.getStyleClass().removeAll("error", "success");
        statusLabel.getStyleClass().add(isError ? "error" : "success");
        statusLabel.setVisible(true);
        
        // Fade in animation
        statusLabel.setOpacity(0);
        FadeTransition fadeIn = new FadeTransition(Duration.millis(200), statusLabel);
        fadeIn.setFromValue(0);
        fadeIn.setToValue(1);
        fadeIn.play();
        
        // Start dots animation for non-error messages (like "Encrypting and sending...")
        if (!isError && !message.startsWith("✓") && !message.startsWith("✗")) {
            startDotsAnimation(message);
        }
    }
    
    /**
     * Hide status message with fade-out animation
     */
    public void hideStatus() {
        stopDotsAnimation();
        
        FadeTransition fadeOut = new FadeTransition(Duration.millis(200), statusLabel);
        fadeOut.setFromValue(1);
        fadeOut.setToValue(0);
        fadeOut.setOnFinished(e -> {
            statusLabel.setVisible(false);
        });
        fadeOut.play();
    }
    
    /**
     * Start animated dots for status
     */
    private void startDotsAnimation(String baseText) {
        stopDotsAnimation();
        baseStatusText = baseText;
        
        final int[] dotCount = {0};
        dotsAnimation = new PauseTransition(Duration.millis(400));
        dotsAnimation.setOnFinished(e -> {
            dotCount[0] = (dotCount[0] + 1) % 4;
            String dots = ".".repeat(dotCount[0]);
            statusLabel.setText(baseStatusText + dots);
            dotsAnimation.playFromStart();
        });
        dotsAnimation.play();
    }
    
    /**
     * Stop dots animation
     */
    private void stopDotsAnimation() {
        if (dotsAnimation != null) {
            dotsAnimation.stop();
            dotsAnimation = null;
        }
    }
    
    /**
     * Set button enabled state
     */
    public void setSendButtonEnabled(boolean enabled) {
        if (enabled) {
            sendButton.disableProperty().bind(noteInput.textProperty().isEmpty());
        } else {
            sendButton.disableProperty().unbind();
            sendButton.setDisable(true);
        }
    }
    
    /**
     * Request focus on input field
     */
    public void requestInputFocus() {
        noteInput.requestFocus();
    }
    
    /**
     * Check if KeyEvent matches the shortcut string (e.g., "Alt+Enter", "Ctrl+Shift+S")
     */
    private boolean matchesShortcut(javafx.scene.input.KeyEvent event, String shortcut) {
        if (shortcut == null || shortcut.isEmpty()) {
            return false;
        }
        
        String[] parts = shortcut.split("\\+");
        boolean ctrlRequired = false;
        boolean altRequired = false;
        boolean shiftRequired = false;
        String mainKey = "";
        
        for (String part : parts) {
            String normalized = part.trim();
            if (normalized.equalsIgnoreCase("Ctrl") || normalized.equalsIgnoreCase("Control")) {
                ctrlRequired = true;
            } else if (normalized.equalsIgnoreCase("Alt")) {
                altRequired = true;
            } else if (normalized.equalsIgnoreCase("Shift")) {
                shiftRequired = true;
            } else {
                mainKey = normalized;
            }
        }
        
        // Check modifiers match
        if (event.isControlDown() != ctrlRequired) return false;
        if (event.isAltDown() != altRequired) return false;
        if (event.isShiftDown() != shiftRequired) return false;
        
        // Check main key matches
        String eventKeyName = event.getCode().getName();
        return eventKeyName.equalsIgnoreCase(mainKey);
    }
}
