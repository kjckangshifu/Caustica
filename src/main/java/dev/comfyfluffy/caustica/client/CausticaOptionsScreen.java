package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.components.tabs.GridLayoutTab;
import net.minecraft.client.gui.components.tabs.MenuTabBar;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;

/**
 * Tabbed Caustica ray-tracing settings screen, opened from the "Ray Tracing" section of the vanilla
 * Video Settings screen. Tabs keep each group of options on its own page instead of one long list.
 */
public final class CausticaOptionsScreen extends OptionsSubScreen {
    public static final int TAB_IMAGE = 0;
    public static final int TAB_ATMOSPHERE = 1;
    public static final int TAB_QUALITY = 2;
    public static final int TAB_PERFORMANCE = 3;
    public static final int TAB_DISPLAY = 4;
    private static final int TAB_COUNT = 5;
    private static final String[] TAB_KEYS = {
        "caustica.options.rt.tab.image",
        "caustica.options.rt.tab.atmosphere",
        "caustica.options.rt.tab.quality",
        "caustica.options.rt.tab.performance",
        "caustica.options.rt.tab.display"
    };

    private final int selectedTab;
    private TabManager tabManager;
    private MenuTabBar tabBar;
    private boolean selectingTab;

    public CausticaOptionsScreen(Screen lastScreen, Options options, int selectedTab) {
        super(lastScreen, options, Component.translatable("caustica.options.rt.header"));
        this.selectedTab = Math.clamp(selectedTab, 0, TAB_COUNT - 1);
    }

    public OptionsList optionList() {
        return this.list;
    }

    @Override
    protected void init() {
        this.tabManager = new TabManager(this::addRenderableWidget, this::removeWidget,
                this::onTabSelected, tab -> { });
        MenuTabBar.Builder builder = MenuTabBar.builder(this.tabManager, this.width);
        for (String key : TAB_KEYS) {
            builder.addTab(Component.translatable(key), new GridLayoutTab());
        }
        this.tabBar = this.addRenderableWidget(builder.build());
        this.selectingTab = true;
        super.init();
        this.tabBar.selectTab(this.selectedTab, false);
        this.selectingTab = false;
    }

    /** The tab bar takes the header slot, so the plain title header is skipped. */
    @Override
    protected void addTitle() {
    }

    @Override
    protected void addOptions() {
        switch (this.selectedTab) {
            case TAB_IMAGE -> RtVideoOptions.addImageOptions(this.list);
            case TAB_ATMOSPHERE -> RtVideoOptions.addAtmosphereOptions(this.list);
            case TAB_QUALITY -> RtVideoOptions.addQualityOptions(this.list);
            case TAB_PERFORMANCE -> RtVideoOptions.addPerformanceOptions(this.list);
            case TAB_DISPLAY -> RtVideoOptions.addDisplayOptions(this.list);
            default -> {
            }
        }
    }

    @Override
    protected void repositionElements() {
        if (this.tabBar == null) {
            return;
        }
        this.tabBar.arrangeElements(this.width);
        this.layout.setHeaderHeight(this.tabBar.getRectangle().bottom() + 3);
        this.layout.arrangeElements();
        if (this.list != null) {
            this.list.updateSize(this.width, this.layout);
        }
    }

    private void onTabSelected(Tab tab) {
        if (this.selectingTab || this.tabBar == null) {
            return;
        }
        int index = this.tabBar.getTabs().indexOf(tab);
        if (index < 0 || index == this.selectedTab) {
            return;
        }
        CausticaConfig.save();
        this.minecraft.gui.setScreen(new CausticaOptionsScreen(this.lastScreen, this.options, index));
    }

    @Override
    public void removed() {
        super.removed();
        CausticaConfig.save();
    }
}
