# theme-helper

为 [Halo](https://www.halo.run/) 主题提供辅助数据的插件，服务于 [theme-handsome](https://github.com/lhw/theme-handsome)。

主题模板自带的 finder 有两个硬限制：

1. `categoryFinder.listAll()` 会跳过隐藏分类（`hideFromList=true`），例如「瞬间」分类，模板拿不到它的 `metadata.name` 和 permalink。
2. 评论与标签没有按分类筛选的能力，模板只能先列举全站数据再手动聚合。

本插件直接读 Halo 扩展仓库，把聚合结果通过**公开只读 API**和**模板 finder**提供给主题。

## 一、公开只读 API

基础路径：`/apis/api.theme-helper.halo.run/v1alpha1`

| 端点 | 参数 | 说明 |
| --- | --- | --- |
| `GET /comments` | `category`（可选，slug）<br>`tag`（可选，slug）<br>`size`（默认 5，范围 1–50） | 最新评论，按时间倒序。两者都传为分类 × 标签交叉筛选；只传 `tag` 为该标签下所有文章的评论；都不传为全站最新评论。 |
| `GET /tags` | `category`（必填，slug）<br>`size`（默认 0，0 表示不截断） | 某分类下文章的标签聚合，去重并按引用次数降序。返回 `name / displayName / slug / count`。 |
| `GET /categories` | `tag`（必填，slug）<br>`size`（默认 0） | 某标签下文章所归属的**直接父分类**聚合，不递归祖先，包含隐藏分类（瞬间）。返回 `name / displayName / slug / permalink / count`。用于标签页右栏的分类卡片，点击后带 `?category=<slug>` 进入交叉筛选视图。 |

说明：

- 参数中的分类与标签统一使用 **slug**（即路由名），与页面 URL 上的 `?category=` 一致。插件内部负责把 slug 解析成 `metadata.name`。
- 所有 API 匿名可访问（插件附带匿名角色模板授权）。前端用同源 `fetch` 即可自动携带登录态。
- `size` 对评论 API 约束在 1–50；对标签/分类聚合 API，`size<=0` 表示返回全部。

## 二、模板 finder：`themeDataFinder`

在 Thymeleaf 模板中可直接调用。

| 方法 | 说明 |
| --- | --- |
| `getCategory(slug)` | 按 `spec.slug` **精确**定位分类（含隐藏分类），返回 `name / displayName / slug / permalink`。只认 slug 一种写法，不使用 `metadata.name` 或 `displayName` 兜底。 |
| `latestComments(size)` | 全站最新评论（服务端直出），可见性规则与 `/comments` 完全一致。 |

典型用法：

```html
<th:block th:with="momCatInfo=${themeDataFinder.getCategory(moments)}, momCat=${momCatInfo.name}">
```

`getCategory` 只按 slug 定位：主题配置项 `moments_category`、`custom_category_slug` 以及 URL 的 `?category=` 填的都是 slug，收严为单一口径可以避免同名/中文歧义，并省去多次遍历匹配的开销。

## 三、可见性规则

文章与评论两个维度都按请求者权限判断：

| 请求者 | 文章 | 评论 |
| --- | --- | --- |
| 匿名 | 仅 `visible=PUBLIC` | `approved=true AND hidden=false` |
| 普通登录 | 其可见的全部文章（含 `PRIVATE`） | 公开的 + 自己发的（含隐藏的） |
| 有 `role-template-view-comments` 权限 | 同上 | 全部未删除评论（含隐藏/待审） |

因此私有文章下的评论不会泄露给匿名访客；管理员可见的隐藏评论也能正常展示。

## 四、评论头像

头像策略由 [plugin-comment-next](https://github.com/acanyo/plugin-comment-next) 后端负责，本插件不解析邮箱哈希、不拼第三方头像地址：直接调用 next 插件的公开评论接口，取它按当前配置算好的 `owner.avatar`。

- 匿名请求：沿用 next 插件的 `publicOnly=true` 公开列表。
- 登录请求：用 `publicOnly=false`，并把当前请求的 `Authorization` / `Cookie` 头透传给 next 插件，使隐藏评论也能取到头像。

## 五、兼容性

- Halo `>= 2.23.0`
- Java 21
- 构建：`./gradlew clean jar`，产物在 `build/libs/plugin-theme-helper-<version>.jar`

## 许可

MIT
