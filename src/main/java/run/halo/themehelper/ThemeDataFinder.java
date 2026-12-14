package run.halo.themehelper;

import java.util.List;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import run.halo.app.theme.finders.Finder;

/**
 * 暴露给 handsome 主题模板使用的分类定位 finder。
 *
 * <p>主题自带的 categoryFinder.listAll() 会跳过 hideFromList=true 的分类，
 * 而瞬间分类正是隐藏分类；这里提供按 slug 定位（含隐藏分类）的能力，
 * 让模板可以拿到真实的 metadata.name 与 permalink。
 * 只认 spec.slug 一种标识：主题配置项 moments_category / custom_category_slug
 * 与 URL 的 ?category= 参数填的都是 slug，多写法兜底既不严谨也有额外遍历开销。
 */
@Finder("themeDataFinder")
@RequiredArgsConstructor
public class ThemeDataFinder {

    private final ThemeDataService themeDataService;

    /** 按 spec.slug 精确定位分类（含隐藏分类）。 */
    public Mono<ThemeDataService.CategoryInfo> getCategory(String categoryRef) {
        return themeDataService.findCategoryByDisplayName(categoryRef);
    }

    /**
     * 全站最新评论，供首页右栏服务端直出。
     * 登录可见权限内全部文章（含私有）下的评论，匿名仅公开文章下的评论；
     * 与 theme-helper 的分类评论 API 使用同一套可见性规则。
     */
    public Mono<List<ThemeDataService.CommentItem>> latestComments(int size) {
        int safeSize = Math.max(1, Math.min(size, 50));
        return themeDataService.viewerContext()
            .flatMap(viewer -> themeDataService.listGlobalComments(safeSize, viewer));
    }
}
