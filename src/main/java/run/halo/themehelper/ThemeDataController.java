package run.halo.themehelper;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/** 供 handsome 主题右栏调用的分类聚合数据 API（公开只读）。 */
@RestController
@RequestMapping("/apis/api.theme-helper.halo.run/v1alpha1")
@RequiredArgsConstructor
public class ThemeDataController {

    private final ThemeDataService dataService;

    /**
     * 最新评论。category 可选（分类 slug）；tag 可选（标签 slug）。
     * 两者都传表示分类×标签交叉筛选；只传 tag 表示全站该标签下文章的评论；都不传为全站最新评论。
     */
    @GetMapping("/comments")
    public Mono<ResponseEntity<List<ThemeDataService.CommentItem>>> comments(
        @RequestParam(value = "category", required = false) String category,
        @RequestParam(value = "tag", required = false) String tag,
        @RequestParam(value = "size", required = false, defaultValue = "5") int size
    ) {
        int safeSize = Math.max(1, Math.min(size, 50));
        return dataService.viewerContext().flatMap(viewer ->
            dataService.listComments(category, tag, safeSize, viewer)
                .map(ResponseEntity::ok));
    }

    /** 某分类下文章的标签聚合（去重 + 引用计数，按次数降序）。 */
    @GetMapping("/tags")
    public Mono<ResponseEntity<List<ThemeDataService.TagItem>>> tags(
        @RequestParam("category") String category,
        @RequestParam(value = "size", required = false, defaultValue = "0") int size
    ) {
        return dataService.viewerContext().flatMap(viewer ->
            dataService.listTags(category, viewer.loggedIn())
                .map(items -> {
                    if (size > 0 && items.size() > size) return items.subList(0, size);
                    return items;
                })
                .map(ResponseEntity::ok));
    }

    /**
     * 标签页右栏：该标签下文章所归属的直接父分类聚合（含隐藏分类），按引用次数降序。
     * tag 传标签的 slug；size>0 时截断。
     */
    @GetMapping("/categories")
    public Mono<ResponseEntity<List<ThemeDataService.CategoryTagItem>>> categories(
        @RequestParam("tag") String tag,
        @RequestParam(value = "size", required = false, defaultValue = "0") int size
    ) {
        return dataService.viewerContext().flatMap(viewer ->
            dataService.listCategoriesByTag(tag, viewer.loggedIn())
                .map(items -> {
                    if (size > 0 && items.size() > size) return items.subList(0, size);
                    return items;
                })
                .map(ResponseEntity::ok));
    }

}
