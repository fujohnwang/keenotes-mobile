package cn.keevol.keenotes.mobilefx;

import javafx.animation.PauseTransition;
import javafx.beans.value.ChangeListener;
import javafx.event.EventHandler;
import javafx.scene.Scene;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.util.Duration;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * Desktop-style main view with sidebar navigation
 */
public class DesktopMainView extends BorderPane {
    
    // Components
    private final SidebarView sidebar;
    private final MainContentArea mainContent;
    private PauseTransition onThisDayMidnightRefreshTimer;

    // Listener reference for dispose pattern
    private final ChangeListener<Boolean> onThisDaySettingListener;
    private boolean awaitingNavigationCharacter;
    private final EventHandler<KeyEvent> shortcutHandler = this::handleShortcut;
    private final EventHandler<KeyEvent> shortcutCharacterFilter = event -> {
        // KEY_TYPED has no key code. A new press or a release ends the previous press's text sequence.
        if (awaitingNavigationCharacter && event.getEventType() == KeyEvent.KEY_TYPED) {
            event.consume();
        }
        awaitingNavigationCharacter = false;
    };
    private final ChangeListener<Scene> shortcutSceneListener = (obs, oldScene, newScene) -> {
        detachKeyboardShortcuts(oldScene);
        if (newScene != null) {
            newScene.addEventFilter(KeyEvent.ANY, shortcutCharacterFilter);
            newScene.addEventHandler(KeyEvent.KEY_PRESSED, shortcutHandler);
        }
    };
    
    // Current mode
    private ViewMode currentMode = ViewMode.NOTE;
    
    public enum ViewMode {
        NOTE,       // Note input and recent notes
        ON_THIS_DAY, // Notes from the same month/day in past years
        SEARCH,     // Search notes
        REVIEW,     // Review notes by period
        SETTINGS    // Settings
    }
    
    public DesktopMainView() {
        getStyleClass().add("desktop-main-view");
        
        // Create components
        sidebar = new SidebarView(this::onNavigationChanged);
        mainContent = new MainContentArea(this::switchToMode);
        
        // Setup layout
        setupLayout();
        
        // Setup keyboard shortcuts
        sceneProperty().addListener(shortcutSceneListener);
        setupOnThisDayDateRefresh();

        // Initialize listener field for SettingsService
        onThisDaySettingListener = (obs, oldVal, newVal) -> {
            sidebar.refreshOnThisDayAvailability();
            if (Boolean.TRUE.equals(newVal)) {
                scheduleNextOnThisDayDateRefresh();
            } else {
                stopOnThisDayDateRefresh();
                if (currentMode == ViewMode.ON_THIS_DAY) {
                    switchToMode(ViewMode.NOTE);
                }
            }
        };
        SettingsService.getInstance().showOnThisDayInYearsPastProperty().addListener(onThisDaySettingListener);

        // Initialize with Note mode
        switchToMode(ViewMode.NOTE);
    }
    
    private void setupLayout() {
        // Left: Sidebar (fixed width ~250px)
        setLeft(sidebar);
        sidebar.setPrefWidth(250);
        sidebar.setMinWidth(250);
        sidebar.setMaxWidth(250);
        
        // Center: Main content area (flexible, no footer)
        setCenter(mainContent);
    }
    
    private void detachKeyboardShortcuts(Scene scene) {
        awaitingNavigationCharacter = false;
        if (scene != null) {
            scene.removeEventFilter(KeyEvent.ANY, shortcutCharacterFilter);
            scene.removeEventHandler(KeyEvent.KEY_PRESSED, shortcutHandler);
        }
    }

    private void handleShortcut(KeyEvent event) {
        if (isDisabled()) return;
        SettingsService settings = SettingsService.getInstance();
        KeyCodeCombination takeNoteShortcut = parseShortcut(settings.getTakeNoteShortcut());
        if (takeNoteShortcut != null && takeNoteShortcut.match(event)) {
            event.consume();
            awaitingNavigationCharacter = true;
            switchToNoteAndFocus();
            return;
        }

        KeyCodeCombination searchShortcut = parseShortcut(settings.getSearchShortcut());
        if (searchShortcut != null && searchShortcut.match(event)) {
            event.consume();
            awaitingNavigationCharacter = true;
            switchToSearchAndFocus();
            return;
        }

        KeyCodeCombination zoomInShortcut = parseShortcut(settings.getZoomInShortcut());
        if (zoomInShortcut != null && zoomInShortcut.match(event)) {
            event.consume();
            settings.zoomIn();
            return;
        }

        KeyCodeCombination zoomOutShortcut = parseShortcut(settings.getZoomOutShortcut());
        if (zoomOutShortcut != null && zoomOutShortcut.match(event)) {
            event.consume();
            settings.zoomOut();
        }
    }

    private void setupOnThisDayDateRefresh() {
        sceneProperty().addListener((obs, oldScene, newScene) -> {
            if (newScene == null) {
                stopOnThisDayDateRefresh();
                return;
            }
            scheduleNextOnThisDayDateRefresh();
        });
    }

    private void stopOnThisDayDateRefresh() {
        if (onThisDayMidnightRefreshTimer != null) {
            onThisDayMidnightRefreshTimer.stop();
            onThisDayMidnightRefreshTimer = null;
        }
    }

    private void scheduleNextOnThisDayDateRefresh() {
        stopOnThisDayDateRefresh();

        if (!SettingsService.getInstance().getShowOnThisDayInYearsPast()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        LocalDateTime nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay();
        long delayMillis = Math.max(1000, ChronoUnit.MILLIS.between(now, nextMidnight));

        onThisDayMidnightRefreshTimer = new PauseTransition(Duration.millis(delayMillis));
        onThisDayMidnightRefreshTimer.setOnFinished(event -> {
            sidebar.refreshOnThisDayAvailability();
            if (currentMode == ViewMode.ON_THIS_DAY) {
                mainContent.loadOnThisDayNotes();
            }
            scheduleNextOnThisDayDateRefresh();
        });
        onThisDayMidnightRefreshTimer.play();
    }
    
    /**
     * Parse shortcut string to KeyCodeCombination
     * Format: "Alt+Shift+S", "Ctrl+Shift+F", etc.
     */
    private KeyCodeCombination parseShortcut(String shortcut) {
        if (shortcut == null || shortcut.isEmpty()) {
            return null;
        }
        
        try {
            String[] parts = shortcut.split("\\+");
            if (parts.length < 2) {
                return null;
            }
            
            // Last part is the key
            String keyPart = parts[parts.length - 1].trim().toUpperCase();
            KeyCode keyCode = KeyCode.valueOf(keyPart);
            
            // Parse modifiers
            KeyCombination.Modifier[] modifiers = new KeyCombination.Modifier[parts.length - 1];
            for (int i = 0; i < parts.length - 1; i++) {
                String mod = parts[i].trim().toLowerCase();
                modifiers[i] = switch (mod) {
                    case "alt" -> KeyCombination.ALT_DOWN;
                    case "ctrl", "control" -> KeyCombination.CONTROL_DOWN;
                    case "shift" -> KeyCombination.SHIFT_DOWN;
                    case "meta", "cmd", "command" -> KeyCombination.META_DOWN;
                    default -> null;
                };
                if (modifiers[i] == null) {
                    return null;
                }
            }
            
            return new KeyCodeCombination(keyCode, modifiers);
        } catch (Exception e) {
            System.err.println("[DesktopMainView] Failed to parse shortcut: " + shortcut + " - " + e.getMessage());
            return null;
        }
    }
    
    /**
     * Switch to note mode and focus on note input
     */
    public void switchToNoteAndFocus() {
        switchToMode(ViewMode.NOTE);
        javafx.application.Platform.runLater(() -> {
            mainContent.focusNoteInput();
        });
    }

    /**
     * Switch to search mode and focus on search input
     */
    public void switchToSearchAndFocus() {
        switchToMode(ViewMode.SEARCH);
        // Request focus on search input after mode switch
        javafx.application.Platform.runLater(() -> {
            mainContent.focusSearchInput();
        });
    }
    
    /**
     * Handle navigation button clicks
     */
    private void onNavigationChanged(ViewMode mode) {
        if (mode == ViewMode.SEARCH) {
            // Always focus search input when switching to search mode
            switchToSearchAndFocus();
        } else if (currentMode != mode) {
            switchToMode(mode);
        }
    }
    
    /**
     * Switch to a different view mode
     */
    private void switchToMode(ViewMode mode) {
        switchToMode(mode, true);
    }
    
    /**
     * Switch to a different view mode
     * @param mode The view mode to switch to
     * @param loadDefaultData Whether to load default data for the mode
     */
    private void switchToMode(ViewMode mode, boolean loadDefaultData) {
        if (mode == ViewMode.ON_THIS_DAY && !SettingsService.getInstance().getShowOnThisDayInYearsPast()) {
            mode = ViewMode.NOTE;
        }

        System.out.println("[DesktopMainView] Switching to mode: " + mode + ", loadDefaultData: " + loadDefaultData);
        currentMode = mode;
        
        // Update sidebar selection
        sidebar.setSelectedMode(mode);
        
        // Update main content
        mainContent.showMode(mode);
        
        // Load data for specific modes
        if (loadDefaultData) {
            if (mode == ViewMode.NOTE) {
                mainContent.refreshRecentNotes();
            } else if (mode == ViewMode.REVIEW) {
                mainContent.loadReviewNotes("7 days");
            } else if (mode == ViewMode.ON_THIS_DAY) {
                mainContent.loadOnThisDayNotes();
            }
        }
    }
    
    /**
     * Handle review period selection
     */
    public void onReviewPeriodSelected(String period) {
        System.out.println("[DesktopMainView] Review period selected: " + period);
        // Switch to REVIEW mode without loading default data
        switchToMode(ViewMode.REVIEW, false);
        // Load the selected period
        mainContent.loadReviewNotes(period);
    }
    
    /**
     * Handle settings sub item selection
     */
    public void onSettingsSubItemSelected(String subItem) {
        System.out.println("[DesktopMainView] Settings sub item selected: " + subItem);
        // Ensure we're in SETTINGS mode
        if (currentMode != ViewMode.SETTINGS) {
            switchToMode(ViewMode.SETTINGS, false);
        }
        // Tell SettingsView to show the sub view
        if (mainContent.getSettingsView() != null) {
            mainContent.getSettingsView().showSubView(subItem);
        }
    }
    
    /**
     * Show popup notification
     */
    public void showPopupNotification(String message) {
        // TODO: Implement popup notification UI
        System.out.println("[DesktopMainView] Notification: " + message);
    }
    
    /**
     * Get current view mode
     */
    public ViewMode getCurrentMode() {
        return currentMode;
    }
    
    /**
     * Switch to Note mode (public method for external calls)
     */
    public void switchToNoteMode() {
        switchToMode(ViewMode.NOTE);
    }
    
    /**
     * Switch to Settings mode (public method for external calls)
     */
    public void switchToSettingsMode() {
        switchToMode(ViewMode.SETTINGS);
    }
    
    /**
     * Remove all listeners registered on singleton services.
     */
    public void dispose() {
        sceneProperty().removeListener(shortcutSceneListener);
        detachKeyboardShortcuts(getScene());
        SettingsService.getInstance().showOnThisDayInYearsPastProperty().removeListener(onThisDaySettingListener);
        mainContent.dispose();
        sidebar.dispose();
        stopOnThisDayDateRefresh();
    }

    /**
     * Get the sidebar (for status updates from Main)
     */
    public SidebarView getSidebar() {
        return sidebar;
    }
}
