package run.halo.themehelper;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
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
     * 某分类的最新评论。category 传分类的 metadata.name；tag 可选，传标签的 metadata.name
     * 表示只要"该分类下带此标签的文章"的评论（分类×标签交叉）。
     */
    @GetMapping("/comments")
    public Mono<ResponseEntity<List<ThemeDataService.CommentItem>>> comments(
        @RequestParam("category") String category,
        @RequestParam(value = "tag", required = false) String tag,
        @RequestParam(value = "size", required = false, defaultValue = "5") int size
    ) {
        int safeSize = Math.max(1, Math.min(size, 50));
        return isLoggedIn().flatMap(loggedIn ->
            dataService.listComments(category, tag, safeSize, loggedIn)
                .map(ResponseEntity::ok));
    }

    /** 某分类下文章的标签聚合（去重 + 引用计数，按次数降序）。 */
    @GetMapping("/tags")
    public Mono<ResponseEntity<List<ThemeDataService.TagItem>>> tags(
        @RequestParam("category") String category,
        @RequestParam(value = "size", required = false, defaultValue = "0") int size
    ) {
        return isLoggedIn().flatMap(loggedIn ->
            dataService.listTags(category, loggedIn)
                .map(items -> {
                    if (size > 0 && items.size() > size) return items.subList(0, size);
                    return items;
                })
                .map(ResponseEntity::ok));
    }

    /**
     * 当前请求是否登录；匿名返回 false。与评论插件行为一致：登录可见私有，匿名仅公开。
     */
    private Mono<Boolean> isLoggedIn() {
        return ReactiveSecurityContextHolder.getContext()
            .map(ctx -> ctx.getAuthentication() != null
                && ctx.getAuthentication().getName() != null
                && !ctx.getAuthentication().getName().isBlank()
                && !"anonymousUser".equals(ctx.getAuthentication().getName()))
            .defaultIfEmpty(false);
    }
}
