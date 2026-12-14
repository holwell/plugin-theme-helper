package run.halo.themehelper;

import static run.halo.app.extension.index.query.Queries.and;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.or;
import static run.halo.app.extension.index.query.Queries.isNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.reactive.ServerWebExchangeContextFilter;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.content.Category;
import run.halo.app.core.extension.content.Comment;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.UserService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.core.extension.content.Tag;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Ref;
import run.halo.app.extension.router.selector.FieldSelector;

/**
 * 主题辅助数据聚合：按分类取文章，再聚合评论与标签。
 * 只返回公开、已审核、未删除的数据，供前台匿名访问。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ThemeDataService {

    private final ReactiveExtensionClient client;
    private final UserService userService;

    @Value("${server.port:8090}")
    private int serverPort;

    /**
     * 当前请求是否登录；匿名返回 false。与评论插件默认行为一致：登录可见私有，匿名仅公开。
     * Controller 与 Finder 共用，避免两处判断漂移。
     */
    public static Mono<Boolean> isLoggedIn() {
        return ReactiveSecurityContextHolder.getContext()
            .map(ctx -> ctx.getAuthentication() != null
                && ctx.getAuthentication().getName() != null
                && !ctx.getAuthentication().getName().isBlank()
                && !"anonymousUser".equals(ctx.getAuthentication().getName()))
            .defaultIfEmpty(false);
    }

    /** 请求者可见性上下文：匿名 / 普通登录 / 有查看评论权限的管理员。 */
    public record ViewerContext(boolean loggedIn, boolean privileged, String ownIdentity, String authHeader, String cookieHeader) {}

    /**
     * 解析请求者上下文，评论可见性规则与 Halo 原生 CommentPublicQueryServiceImpl 对齐：
     * 匿名仅公开、普通登录额外可见自己的评论、有 role-template-view-comments 权限者可见全部。
     */
    public Mono<ViewerContext> viewerContext() {
        Mono<String[]> authMono = Mono.deferContextual(ctx -> {
            var exchange = ServerWebExchangeContextFilter.getExchange(ctx).orElse(null);
            if (exchange == null) return Mono.just(new String[]{null, null});
            var headers = exchange.getRequest().getHeaders();
            return Mono.just(new String[]{
                headers.getFirst(HttpHeaders.AUTHORIZATION),
                headers.getFirst(HttpHeaders.COOKIE)
            });
        });
        return authMono.flatMap(auth -> {
            String authHeader = auth[0], cookieHeader = auth[1];
            return ReactiveSecurityContextHolder.getContext()
                .map(ctx -> ctx.getAuthentication() == null ? "" : ctx.getAuthentication().getName())
                .defaultIfEmpty("")
                .map(name -> name == null ? "" : name)
                .flatMap(name -> {
                    if (name.isBlank() || "anonymousUser".equals(name)) {
                        return Mono.just(new ViewerContext(false, false, null, null, null));
                    }
                    String ownIdentity = Comment.CommentOwner.ownerIdentity(User.KIND, name);
                    return userService.hasSufficientRoles(Set.of("role-template-view-comments"))
                        .defaultIfEmpty(false)
                        .map(privileged -> {
                            return new ViewerContext(true, privileged, ownIdentity,
                                authHeader == null || authHeader.isBlank() ? null : authHeader,
                                cookieHeader == null || cookieHeader.isBlank() ? null : cookieHeader);
                        });
                });
        });
    }

    /** 结果：一条评论 + 其所属文章信息。 */
    public record CommentItem(
        String name,
        String author,
        String authorKind,
        String avatar,
        String emailHash,
        String content,
        Instant time,
        String postName,
        String postTitle,
        String postPermalink
    ) {}

    /** 结果：一个标签在该分类下的引用次数。 */
    public record TagItem(String name, String displayName, String slug, int count) {}

    /** 分类定位结果，供主题模板解析隐藏分类（如瞬间分类）。 */
    public record CategoryInfo(String name, String displayName, String slug, String permalink) {}

    /** 标签页右栏的分类聚合结果：标签下文章所属的直接父分类及引用次数。 */
    public record CategoryTagItem(
        String name,
        String displayName,
        String slug,
        String permalink,
        int count
    ) {}

    /**
     * 按 slug 精确定位分类（含 hideFromList=true 的隐藏分类，如瞬间分类）。
     * categoryFinder.listAll() 会过滤隐藏分类，因此这里直接读扩展仓库，
     * 主题模板可借此拿到 metadata.name 与 permalink。
     *
     * <p>只认 spec.slug 一种写法（主题配置项 moments_category / custom_category_slug
     * 以及 URL 的 ?category= 参数填的都是 slug）。不再兼容 metadata.name / displayName：
     * 多写法兜底既不严谨（同名/中文歧义），又需要额外遍历匹配，收严为 slug 精确匹配。
     */
    public Mono<CategoryInfo> findCategoryByDisplayName(String categoryRef) {
        if (categoryRef == null || categoryRef.isBlank()) {
            return Mono.empty();
        }
        return loadCategories().flatMap(all -> {
            Category found = null;
            for (Category c : all) {
                var spec = c.getSpec();
                if (spec != null && categoryRef.equals(spec.getSlug())) {
                    found = c;
                    break;
                }
            }
            if (found == null) {
                return Mono.empty();
            }
            var status = found.getStatus();
            String permalink = status != null && status.getPermalink() != null
                ? status.getPermalink()
                : "/categories/" + found.getSpec().getSlug();
            return Mono.just(new CategoryInfo(
                found.getMetadata().getName(),
                found.getSpec().getDisplayName(),
                found.getSpec().getSlug(),
                permalink));
        });
    }

    /**
     * 取某分类（含其所有子分类）下的公开文章 metadata.name。
     * category 参数允许传 metadata.name、slug 或 displayName。
     */
    private Mono<List<String>> postNamesOfCategory(String categoryRef, boolean includePrivate) {
        return loadCategories().flatMap(all -> {
            String resolved = resolveCategoryName(categoryRef, all);
            if (resolved == null || resolved.isBlank()) return Mono.just(List.of());

            List<String> categoryNames = collectCategoryNames(resolved, all);
            if (categoryNames.isEmpty()) return Mono.just(List.of());

            var options = new ListOptions();
            options.setFieldSelector(FieldSelector.of(in("spec.categories", asObjects(categoryNames))));
            return client.listAll(Post.class, options, Sort.unsorted())
                .filter(post -> isVisiblePost(post, includePrivate))
                .map(post -> post.getMetadata().getName())
                .distinct()
                .collectList();
        });
    }

    /** 一次性加载所有分类，避免重复查询。 */
    private Mono<List<Category>> loadCategories() {
        return client.listAll(Category.class, new ListOptions(), Sort.unsorted()).collectList();
    }

    /** 全站可见文章名（按登录态），用于只按标签筛选、不限分类的场景。 */
    private Mono<List<String>> allVisiblePostNames(boolean includePrivate) {
        return client.listAll(Post.class, new ListOptions(), Sort.unsorted())
            .filter(post -> isVisiblePost(post, includePrivate))
            .map(post -> post.getMetadata().getName())
            .distinct()
            .collectList();
    }

    /** 兼容 metadata.name / slug / displayName 三种写法。 */
    private String resolveCategoryName(String categoryRef, List<Category> all) {
        if (categoryRef == null || categoryRef.isBlank()) return categoryRef;
        for (Category c : all) {
            var meta = c.getMetadata();
            var spec = c.getSpec();
            if (meta != null && categoryRef.equals(meta.getName())) return meta.getName();
            if (spec != null) {
                if (categoryRef.equals(spec.getSlug())) return meta == null ? categoryRef : meta.getName();
                if (categoryRef.equals(spec.getDisplayName())) return meta == null ? categoryRef : meta.getName();
            }
        }
        return categoryRef;
    }

    /** 分类本身 + 所有可级联的后代分类的 metadata.name。 */
    private List<String> collectCategoryNames(String categoryName, List<Category> all) {
        Map<String, Category> byName = new HashMap<>();
        for (Category c : all) {
            var meta = c.getMetadata();
            if (meta != null && meta.getName() != null) byName.put(meta.getName(), c);
        }
        Set<String> result = new HashSet<>();
        result.add(categoryName);
        boolean changed;
        do {
            changed = false;
            for (String name : new ArrayList<>(result)) {
                Category c = byName.get(name);
                if (c == null || c.getSpec() == null || c.getSpec().isPreventParentPostCascadeQuery()) continue;
                List<String> children = c.getSpec().getChildren();
                if (children == null) continue;
                for (String child : children) {
                    if (child != null && result.add(child)) changed = true;
                }
            }
        } while (changed);
        return new ArrayList<>(result);
    }

    private boolean isVisiblePost(Post post, boolean includePrivate) {
        if (post.getMetadata() != null && post.getMetadata().getDeletionTimestamp() != null) return false;
        var spec = post.getSpec();
        if (spec == null || Boolean.TRUE.equals(spec.getDeleted())) return false;
        if (Boolean.FALSE.equals(spec.getPublish())) return false;
        if (spec.getVisible() == null || spec.getVisible() == Post.VisibleEnum.PUBLIC) return true;
        // 登录请求可见私有文章（含 PRIVATE），与评论插件默认行为一致；匿名仅公开。
        return includePrivate;
    }

    /** 文章名 -> Post 映射（用于取标题/链接/标签）。 */
    private Mono<Map<String, Post>> postsByNames(List<String> names) {
        if (names.isEmpty()) return Mono.just(Map.of());
        var options = new ListOptions();
        options.setFieldSelector(FieldSelector.of(in("metadata.name", asObjects(names))));
        return client.listAll(Post.class, options, Sort.unsorted())
            .collectMap(post -> post.getMetadata().getName());
    }

    /**
     * 按分类查最新评论，可选叠加标签交叉筛选（文章需含该标签）。
     */
    public Mono<List<CommentItem>> listComments(String categoryName, String tagName, int size, ViewerContext viewer) {
        Mono<List<String>> baseMono = (categoryName == null || categoryName.isBlank())
            ? allVisiblePostNames(viewer.loggedIn())
            : postNamesOfCategory(categoryName, viewer.loggedIn());
        return baseMono
            .flatMap(postNames -> postsByNames(postNames)
                .flatMap(postMap -> {
                    Mono<List<String>> effectiveMono = Mono.just(new ArrayList<>(postNames));
                    if (tagName != null && !tagName.isBlank()) {
                        effectiveMono = resolveTagName(tagName).map(resolvedTag -> {
                            List<String> effective = new ArrayList<>(postNames);
                            effective.removeIf(name -> !postHasTag(postMap.get(name), resolvedTag));
                            return effective;
                        });
                    }
                    return effectiveMono.flatMap(effective -> {
                        if (effective.isEmpty()) return Mono.just(List.<CommentItem>of());
                        return queryComments(effective, postMap, size, viewer);
                    });
                }));
    }

    /**
     * 全站最新评论（首页右栏）：不限制分类，按登录态决定可见文章范围。
     * 复用 queryComments 的按请求者权限过滤、按时间倒序与头像补全。
     */
    public Mono<List<CommentItem>> listGlobalComments(int size, ViewerContext viewer) {
        return allVisiblePostNames(viewer.loggedIn())
            .flatMap(postNames -> postsByNames(postNames)
                .flatMap(postMap -> queryComments(postNames, postMap, size, viewer)));
    }

    private Mono<String> resolveTagName(String tagRef) {
        return client.listAll(Tag.class, new ListOptions(), Sort.unsorted())
            .filter(tag -> {
                var meta = tag.getMetadata();
                var spec = tag.getSpec();
                return (meta != null && tagRef.equals(meta.getName()))
                    || (spec != null && (tagRef.equals(spec.getSlug()) || tagRef.equals(spec.getDisplayName())));
            })
            .next()
            .map(tag -> tag.getMetadata().getName())
            .defaultIfEmpty(tagRef);
    }

    private boolean postHasTag(Post post, String tagName) {
        if (post == null || post.getSpec() == null || post.getSpec().getTags() == null) return false;
        return post.getSpec().getTags().contains(tagName);
    }

    private Mono<List<CommentItem>> queryComments(List<String> postNames, Map<String, Post> postMap, int size, ViewerContext viewer) {
        var subjectKeys = new ArrayList<String>();
        for (String name : postNames) {
            Ref ref = new Ref();
            ref.setGroup("content.halo.run");
            ref.setVersion("v1alpha1");
            ref.setKind("Post");
            ref.setName(name);
            subjectKeys.add(Comment.toSubjectRefKey(ref));
        }

        // 评论自身可见性：与 Halo 原生规则一致
        // 匿名：approved=true AND hidden=false
        // 管理员：不加 hidden/approved 限制（含隐藏评论）
        // 普通登录：公开的 OR 自己发的（含隐藏评论）
        var publicQuery = and(equal("spec.approved", true), equal("spec.hidden", false));
        var baseQuery = and(
            isNull("metadata.deletionTimestamp"),
            in("spec.subjectRef", asObjects(subjectKeys))
        );
        var query = viewer == null ? baseQuery
            : !viewer.loggedIn() ? and(baseQuery, publicQuery)
            : viewer.privileged() ? baseQuery
            : and(baseQuery, or(publicQuery, equal("spec.owner", viewer.ownIdentity())));
        var options = new ListOptions();
        options.setFieldSelector(FieldSelector.of(query));

        return client.listAll(Comment.class, options, Sort.unsorted())
            .map(comment -> toCommentItem(comment, postMap))
            .filter(Objects::nonNull)
            .collectList()
            .map(items -> items.stream()
                .sorted(commentTimeDesc())
                .limit(size)
                .toList())
            .flatMap(items -> fillAvatarsFromNextPlugin(items, viewer));
    }

    /**
     * 头像策略由评论插件后端负责：直接调用 plugin-comment-next 的公开评论接口，
     * 取它按当前配置（service/audience/urlTemplate）算好的 owner.avatar。
     * 主题侧不解析邮箱哈希、不拼第三方头像地址。
     */
    private Mono<List<CommentItem>> fillAvatarsFromNextPlugin(List<CommentItem> items, ViewerContext viewer) {
        if (items.isEmpty()) return Mono.just(items);
        var byPost = new java.util.LinkedHashMap<String, java.util.List<CommentItem>>();
        for (CommentItem item : items) {
            byPost.computeIfAbsent(item.postName(), k -> new java.util.ArrayList<>()).add(item);
        }
        return reactor.core.publisher.Flux.fromIterable(byPost.keySet())
            .flatMap(postName -> nextAvatars(postName, viewer)
                .map(avatars -> java.util.Map.entry(postName, avatars)))
            .collectMap(java.util.Map.Entry::getKey, java.util.Map.Entry::getValue)
            .map(all -> {
                java.util.List<CommentItem> result = new java.util.ArrayList<>();
                for (CommentItem item : items) {
                    java.util.Map<String, String> avatars = all.get(item.postName());
                    String resolved = avatars == null ? null : avatars.get(item.name());
                    if (resolved == null || resolved.isBlank()) {
                        result.add(item);
                    } else {
                        result.add(new CommentItem(
                            item.name(), item.author(), item.authorKind(), resolved,
                            item.emailHash(), item.content(), item.time(),
                            item.postName(), item.postTitle(), item.postPermalink()));
                    }
                }
                return result;
            });
    }

    /** 调 next 插件公开评论接口，返回 commentName -> owner.avatar。 */
    private Mono<java.util.Map<String, String>> nextAvatars(String postName, ViewerContext viewer) {
        boolean loggedIn = viewer != null && viewer.loggedIn();
        String url = "http://127.0.0.1:" + serverPort
            + "/apis/api.commentnext.xhhao.com/v1alpha1/comments"
            + "?group=content.halo.run&kind=Post&version=v1alpha1"
            + "&name=" + postName + "&size=1000&publicOnly=" + (loggedIn ? "false" : "true");
        var request = WebClient.create().get().uri(url);
        if (loggedIn && viewer.authHeader() != null && !viewer.authHeader().isBlank()) {
            request = request.header(HttpHeaders.AUTHORIZATION, viewer.authHeader());
        }
        if (loggedIn && viewer.cookieHeader() != null && !viewer.cookieHeader().isBlank()) {
            request = request.header(HttpHeaders.COOKIE, viewer.cookieHeader());
        }
        return request.retrieve().bodyToMono(String.class)
            .map(body -> {
                java.util.Map<String, String> result = new java.util.HashMap<>();
                try {
                    JsonNode root = new ObjectMapper().readTree(body);
                    JsonNode list = root.path("items");
                    if (list.isArray()) {
                        for (JsonNode node : list) {
                            String name = node.path("metadata").path("name").asText("");
                            String avatar = node.path("owner").path("avatar").asText("");
                            if (!name.isBlank() && !avatar.isBlank()) result.put(name, avatar);
                        }
                    }
                } catch (Exception ignored) {
                    // 解析失败时保持空映射，头像退回主题侧已有值
                }
                return result;
            })
            .onErrorReturn(new java.util.HashMap<String, String>());
    }

    private Comparator<CommentItem> commentTimeDesc() {
        return (a, b) -> {
            Instant ta = a.time();
            Instant tb = b.time();
            if (ta == null && tb == null) return 0;
            if (ta == null) return 1;
            if (tb == null) return -1;
            return tb.compareTo(ta);
        };
    }

    private CommentItem toCommentItem(Comment comment, Map<String, Post> postMap) {
        var spec = comment.getSpec();
        if (spec == null || spec.getSubjectRef() == null) return null;
        String postName = spec.getSubjectRef().getName();
        Post post = postMap.get(postName);
        String postTitle = "";
        String postPermalink = "/archives/" + postName;
        if (post != null) {
            if (post.getSpec() != null && post.getSpec().getTitle() != null) postTitle = post.getSpec().getTitle();
            if (post.getStatus() != null && post.getStatus().getPermalink() != null) {
                postPermalink = post.getStatus().getPermalink();
            }
        }
        var owner = spec.getOwner();
        String author = owner == null ? "匿名" : (owner.getDisplayName() == null ? "匿名" : owner.getDisplayName());
        String kind = owner == null ? "" : (owner.getKind() == null ? "" : owner.getKind());
        String avatar = owner == null ? "" : owner.getAnnotation(Comment.CommentOwner.AVATAR_ANNO);
        if (avatar == null) avatar = "";
        String emailHash = owner == null ? null : owner.getAnnotation(Comment.CommentOwner.EMAIL_HASH_ANNO);
        String content = stripHtml(spec.getContent() == null ? "" : spec.getContent());
        Instant time = spec.getCreationTime() != null
            ? spec.getCreationTime()
            : (comment.getMetadata() == null ? null : comment.getMetadata().getCreationTimestamp());
        return new CommentItem(
            comment.getMetadata().getName(), author, kind, avatar, emailHash, content, time,
            postName, postTitle, postPermalink
        );
    }

    private String stripHtml(String s) {
        return s.replaceAll("<[^>]*>", "")
            .replace("&nbsp;", " ")
            .replace("`", "")
            .trim();
    }

    /** 按分类聚合标签：统计该分类公开文章上每个标签的引用次数。 */
    public Mono<List<TagItem>> listTags(String categoryName, boolean includePrivate) {
        return postNamesOfCategory(categoryName, includePrivate)
            .flatMap(postNames -> {
                if (postNames.isEmpty()) return Mono.just(List.<TagItem>of());
                var options = new ListOptions();
                options.setFieldSelector(FieldSelector.of(in("metadata.name", asObjects(postNames))));
                return client.listAll(Post.class, options, Sort.unsorted())
                    .filter(post -> isVisiblePost(post, includePrivate))
                    .flatMapIterable(post -> post.getSpec() == null || post.getSpec().getTags() == null
                        ? List.<String>of() : post.getSpec().getTags())
                    .collect(HashMap<String, Integer>::new, (m, t) -> m.merge(t, 1, Integer::sum))
                    .flatMap(counts -> {
                        if (counts.isEmpty()) return Mono.just(List.<TagItem>of());
                        return loadTagNames().map(tagNames -> {
                            List<TagItem> items = new ArrayList<>();
                            counts.forEach((name, count) -> {
                                String[] meta = tagNames.getOrDefault(name, new String[]{name, name, name});
                                items.add(new TagItem(name, meta[0], meta[1], count));
                            });
                            items.sort(Comparator.comparingInt(TagItem::count).reversed()
                                .thenComparing(TagItem::displayName));
                            return items;
                        });
                    });
            });
    }

    private Mono<Map<String, String[]>> loadTagNames() {
        return client.listAll(Tag.class, new ListOptions(), Sort.unsorted())
            .collectMap(tag -> tag.getMetadata().getName(), tag -> {
                var spec = tag.getSpec();
                String display = spec != null && spec.getDisplayName() != null
                    ? spec.getDisplayName() : tag.getMetadata().getName();
                String slug = spec != null && spec.getSlug() != null
                    ? spec.getSlug() : tag.getMetadata().getName();
                return new String[]{display, slug, ""};
            });
    }

    /**
     * 标签页右栏：聚合该标签下文章所归属的「直接父分类」，不递归祖先；
     * 隐藏分类（如瞬间）同样返回，点击后带 category=<slug> 走对应分类视图。
     */
    public Mono<List<CategoryTagItem>> listCategoriesByTag(String tagSlug, boolean includePrivate) {
        if (tagSlug == null || tagSlug.isBlank()) return Mono.just(List.of());
        return resolveTagName(tagSlug).flatMap(tagName -> {
            var options = new ListOptions();
            options.setFieldSelector(FieldSelector.of(in("spec.tags", asObjects(List.of(tagName)))));
            return client.listAll(Post.class, options, Sort.unsorted())
                .filter(post -> isVisiblePost(post, includePrivate))
                .flatMapIterable(post -> {
                    var spec = post.getSpec();
                    return spec == null || spec.getCategories() == null
                        ? List.<String>of() : spec.getCategories();
                })
                .collect(HashMap<String, Integer>::new, (m, name) -> {
                    if (name != null && !name.isBlank()) m.merge(name, 1, Integer::sum);
                })
                .flatMap(counts -> {
                    if (counts.isEmpty()) return Mono.just(List.<CategoryTagItem>of());
                    return loadCategories().map(all -> {
                        Map<String, Category> byName = new HashMap<>();
                        for (Category c : all) {
                            var meta = c.getMetadata();
                            if (meta != null && meta.getName() != null) byName.put(meta.getName(), c);
                        }
                        List<CategoryTagItem> items = new ArrayList<>();
                        counts.forEach((name, count) -> {
                            Category c = byName.get(name);
                            if (c == null) return;
                            var spec = c.getSpec();
                            var status = c.getStatus();
                            String slug = spec != null && spec.getSlug() != null ? spec.getSlug() : name;
                            String display = spec != null && spec.getDisplayName() != null
                                ? spec.getDisplayName() : slug;
                            String permalink = status != null && status.getPermalink() != null
                                ? status.getPermalink() : "/categories/" + slug;
                            items.add(new CategoryTagItem(name, display, slug, permalink, count));
                        });
                        items.sort(Comparator.comparingInt(CategoryTagItem::count).reversed()
                            .thenComparing(CategoryTagItem::displayName));
                        return items;
                    });
                });
        });
    }

    /** in() 的重载要求 Collection<Object>，这里统一转换一次。 */
    private static List<Object> asObjects(Collection<String> values) {
        return new ArrayList<>(values);
    }
}
