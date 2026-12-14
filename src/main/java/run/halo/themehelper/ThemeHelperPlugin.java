package run.halo.themehelper;

import org.springframework.stereotype.Component;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/** 主题辅助 API 插件入口。 */
@Component
public class ThemeHelperPlugin extends BasePlugin {

    public ThemeHelperPlugin(PluginContext pluginContext) {
        super(pluginContext);
    }

    @Override
    public void start() {
        // 无初始化逻辑，纯 API 插件。
    }

    @Override
    public void stop() {
    }
}
