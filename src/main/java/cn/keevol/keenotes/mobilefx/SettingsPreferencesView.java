package cn.keevol.keenotes.mobilefx;

import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;

/**
 * Preferences settings view (UI preferences, shortcuts, etc.)
 */
public class SettingsPreferencesView extends VBox {
    
    private final SettingsService settings;
    private final ToggleSwitch copyToClipboardToggle;
    private final ToggleSwitch showOverviewCardToggle;
    private final ToggleSwitch showSidebarCharactersToggle;
    private final ToggleSwitch showOnThisDayToggle;
    private final ToggleSwitch showSyncChannelStatusToggle;
    private final ToggleSwitch themeToggle;
    private final ComboBox<String> noteFontFamilyComboBox;
    private final KeyCaptureField takeNoteShortcutField;
    private final KeyCaptureField searchShortcutField;
    private final KeyCaptureField sendShortcutField;
    private final KeyCaptureField zoomInShortcutField;
    private final KeyCaptureField zoomOutShortcutField;
    private boolean loadingSettings;
    
    public SettingsPreferencesView() {
        this.settings = SettingsService.getInstance();
        
        setPadding(new Insets(24));
        setSpacing(16);
        setAlignment(Pos.TOP_CENTER);
        
        // Copy to clipboard toggle
        copyToClipboardToggle = new ToggleSwitch();
        copyToClipboardToggle.selectedProperty().addListener((obs, oldVal, newVal) -> {
            settings.setCopyToClipboardOnPost(newVal);
            settings.save();
        });

        // Show Overview Card toggle
        showOverviewCardToggle = new ToggleSwitch();
        showOverviewCardToggle.selectedProperty().addListener((obs, oldVal, newVal) -> {
            settings.setShowOverviewCard(newVal);
            settings.save();
        });

        // Show Sidebar Characters toggle
        showSidebarCharactersToggle = new ToggleSwitch();
        showSidebarCharactersToggle.selectedProperty().addListener((obs, oldVal, newVal) -> {
            if (loadingSettings) {
                return;
            }
            settings.setShowSidebarCharacters(newVal);
            settings.save();
        });

        // Show On This Day toggle
        showOnThisDayToggle = new ToggleSwitch();
        showOnThisDayToggle.selectedProperty().addListener((obs, oldVal, newVal) -> {
            settings.setShowOnThisDayInYearsPast(newVal);
            settings.save();
        });

        // Show Sync Channel Status toggle
        showSyncChannelStatusToggle = new ToggleSwitch();
        showSyncChannelStatusToggle.selectedProperty().addListener((obs, oldVal, newVal) -> {
            settings.setShowSyncChannelStatus(newVal);
            settings.save();
        });

        // Theme toggle
        themeToggle = new ToggleSwitch();
        themeToggle.selectedProperty().addListener((obs, oldVal, newVal) -> {
            ThemeService.Theme theme = newVal ? ThemeService.Theme.LIGHT : ThemeService.Theme.DARK;
            ThemeService.getInstance().setTheme(theme);
        });

        // Note card font family
        noteFontFamilyComboBox = new ComboBox<>(FXCollections.observableArrayList(settings.getAvailableNoteFontFamilies()));
        noteFontFamilyComboBox.getStyleClass().add("review-period-select");
        noteFontFamilyComboBox.setMaxWidth(Double.MAX_VALUE);
        noteFontFamilyComboBox.setVisibleRowCount(16);
        noteFontFamilyComboBox.setButtonCell(new FontFamilyListCell());
        noteFontFamilyComboBox.setCellFactory(listView -> new FontFamilyListCell());
        noteFontFamilyComboBox.valueProperty().addListener((obs, oldVal, newVal) -> {
            if (loadingSettings || newVal == null || newVal.isBlank() || newVal.equals(oldVal)) {
                return;
            }
            settings.setNoteFontFamily(newVal);
            settings.save();
        });

        // Take Note shortcut
        takeNoteShortcutField = new KeyCaptureField();
        takeNoteShortcutField.focusedProperty().addListener((obs, wasFocused, isNowFocused) -> {
            if (wasFocused && !isNowFocused) {
                String shortcut = takeNoteShortcutField.getShortcut();
                if (shortcut != null && !shortcut.isEmpty()) {
                    settings.setTakeNoteShortcut(shortcut);
                    settings.save();
                }
            }
        });

        // Search shortcut
        searchShortcutField = new KeyCaptureField();
        searchShortcutField.focusedProperty().addListener((obs, wasFocused, isNowFocused) -> {
            if (wasFocused && !isNowFocused) {
                String shortcut = searchShortcutField.getShortcut();
                if (shortcut != null && !shortcut.isEmpty()) {
                    settings.setSearchShortcut(shortcut);
                    settings.save();
                }
            }
        });

        // Send shortcut
        sendShortcutField = new KeyCaptureField();
        sendShortcutField.focusedProperty().addListener((obs, wasFocused, isNowFocused) -> {
            if (wasFocused && !isNowFocused) {
                String shortcut = sendShortcutField.getShortcut();
                if (shortcut != null && !shortcut.isEmpty()) {
                    settings.setSendShortcut(shortcut);
                    settings.save();
                }
            }
        });

        // Zoom in shortcut
        zoomInShortcutField = new KeyCaptureField();
        zoomInShortcutField.focusedProperty().addListener((obs, wasFocused, isNowFocused) -> {
            if (wasFocused && !isNowFocused) {
                String shortcut = zoomInShortcutField.getShortcut();
                if (shortcut != null && !shortcut.isEmpty()) {
                    settings.setZoomInShortcut(shortcut);
                    settings.save();
                }
            }
        });

        // Zoom out shortcut
        zoomOutShortcutField = new KeyCaptureField();
        zoomOutShortcutField.focusedProperty().addListener((obs, wasFocused, isNowFocused) -> {
            if (wasFocused && !isNowFocused) {
                String shortcut = zoomOutShortcutField.getShortcut();
                if (shortcut != null && !shortcut.isEmpty()) {
                    settings.setZoomOutShortcut(shortcut);
                    settings.save();
                }
            }
        });

        // Build UI
        getChildren().addAll(
            createToggleRow("Copy to clipboard on post success", copyToClipboardToggle),
            createToggleRow("Show Overview Card", showOverviewCardToggle),
            createToggleRow("Show Sidebar Characters", showSidebarCharactersToggle),
            createToggleRow("On this day in years past", showOnThisDayToggle),
            createToggleRow("Show Sync Channel Status", showSyncChannelStatusToggle),
            createToggleRow("Light Theme", themeToggle),
            createFieldRow("Note Card font", noteFontFamilyComboBox,
                "Use any font available on this system. Missing fonts on another OS will fall back automatically."),
            createShortcutRow("Take Note shortcut", takeNoteShortcutField,
                "Click the field and press your desired key combination (e.g., Alt+T)"),
            createShortcutRow("Search shortcut", searchShortcutField, 
                "Click the field and press your desired key combination (e.g., Ctrl+Shift+F)"),
            createShortcutRow("Send shortcut", sendShortcutField,
                "Click the field and press your desired key combination (e.g., Alt+Enter)"),
            createShortcutRow("Zoom in shortcut", zoomInShortcutField,
                "Increase Note Card font size (e.g., Meta+EQUALS)"),
            createShortcutRow("Zoom out shortcut", zoomOutShortcutField,
                "Decrease Note Card font size (e.g., Meta+MINUS)")
        );
        
        loadSettings();
    }

    public void dispose() {
        takeNoteShortcutField.dispose();
        searchShortcutField.dispose();
        sendShortcutField.dispose();
        zoomInShortcutField.dispose();
        zoomOutShortcutField.dispose();
    }
    
    private HBox createToggleRow(String labelText, ToggleSwitch toggle) {
        Label label = new Label(labelText);
        label.getStyleClass().add("field-label");
        label.setMinWidth(259);
        label.setMaxWidth(259);
        label.setAlignment(Pos.CENTER_RIGHT);

        HBox row = new HBox(16, label, toggle);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }
    
    private HBox createShortcutRow(String labelText, KeyCaptureField field, String hintText) {
        return createFieldRow(labelText, field, hintText);
    }

    private HBox createFieldRow(String labelText, Node field, String hintText) {
        Label label = new Label(labelText);
        label.getStyleClass().add("field-label");
        label.setAlignment(Pos.CENTER_RIGHT);

        Label hint = new Label(hintText);
        hint.getStyleClass().add("field-hint");

        VBox fieldWithHint = new VBox(6, field, hint);
        HBox.setHgrow(fieldWithHint, Priority.ALWAYS);
        if (field instanceof javafx.scene.control.Control control) {
            control.setMaxWidth(Double.MAX_VALUE);
        }

        VBox labelWrapper = new VBox(label);
        labelWrapper.setAlignment(Pos.TOP_RIGHT);
        labelWrapper.setPadding(new Insets(8, 0, 0, 0));
        labelWrapper.setMinWidth(259);
        labelWrapper.setMaxWidth(259);

        HBox row = new HBox(16, labelWrapper, fieldWithHint);
        row.setAlignment(Pos.TOP_LEFT);
        return row;
    }
    
    private void loadSettings() {
        loadingSettings = true;
        try {
            copyToClipboardToggle.setSelected(settings.getCopyToClipboardOnPost());
            showOverviewCardToggle.setSelected(settings.getShowOverviewCard());
            showSidebarCharactersToggle.setSelected(settings.getShowSidebarCharacters());
            showOnThisDayToggle.setSelected(settings.getShowOnThisDayInYearsPast());
            showSyncChannelStatusToggle.setSelected(settings.getShowSyncChannelStatus());
            themeToggle.setSelected(ThemeService.getInstance().getCurrentTheme() == ThemeService.Theme.LIGHT);
            noteFontFamilyComboBox.setValue(settings.getEffectiveNoteFontFamily());
            takeNoteShortcutField.setShortcut(settings.getTakeNoteShortcut());
            searchShortcutField.setShortcut(settings.getSearchShortcut());
            sendShortcutField.setShortcut(settings.getSendShortcut());
            zoomInShortcutField.setShortcut(settings.getZoomInShortcut());
            zoomOutShortcutField.setShortcut(settings.getZoomOutShortcut());
        } finally {
            loadingSettings = false;
        }
    }

    private static final class FontFamilyListCell extends javafx.scene.control.ListCell<String> {
        private final Label name = new Label();
        private final Label preview = new Label("笔记时光 KeeNotes 123");
        private final HBox row = new HBox(16, name, preview);

        FontFamilyListCell() {
            row.setAlignment(Pos.CENTER_LEFT);
            name.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(name, Priority.ALWAYS);
            name.textFillProperty().bind(textFillProperty());
            preview.textFillProperty().bind(textFillProperty());
            // Keep the global font-family rule from overriding the sample.
            preview.fontProperty().bind(itemProperty()
                    .map(family -> Font.font(family, 14))
                    .orElse(Font.getDefault()));
        }

        @Override
        protected void updateItem(String item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null || item.isBlank()) {
                setGraphic(null);
                setAccessibleText(null);
                return;
            }

            name.setText(item);
            setAccessibleText(item);
            setGraphic(row);
        }
    }
}
