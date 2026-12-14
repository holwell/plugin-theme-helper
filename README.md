# theme-helper

一个为 [Halo](https://www.halo.run/) 主题提供辅助数据的 Halo 插件，最初是为 [theme-handsome](https://github.com/lhw/theme-handsome) 主题编写，用于解决主题模板直接做不到、或做得不够高效的几类数据查询。

## 这个插件解决什么问题

Halo 主题模板自带的 finder（`categoryFinder`、`postFinder`、`commentFinder` 等）有两个限制：

1. **`categoryFinder.listAll()` 会跳过隐藏分类**（`hideFromList=true`）。像「瞬间」这类隐藏分类，模板里根本拿不到它的 `metadata.name` 和 permalink。
2. **评论和标签没有「按分类」筛选的能力**。主题想做「某个分类下的最新评论」「某个分类下的标签合集」时，模板只能先列出全站所有分类/评论再手动聚合，既笨重又不精准。

这个插件用 Java 后端直接读 Halo 扩展仓库，绕开上述限制，把聚合好的结果通过公开只读 API 和模板 finder 提供给主题。

## 提供什么能力

### 1. 公开只读 API

基础路径：`/apis/api.theme-helper.halo.run/v1alpha1`

| 端点 | 说明 |
| --- | --- |
| `GET /comments?category=<标识>&tag=<可选>&size=N` | 某分类下文章的最新评论，按时间倒序。`category` 可传 `metadata.name` / `slug` / `displayName`；传 `tag` 时只看「该分类下带此标签的文章」的评论（分类 × 标签交叉筛选）。只返回公开、已审核、未删除、未隐藏的评论。 |
| `GET /tags?category=<标识>&size=N` | 某分类下文章的标签聚合，去重并按引用次数降序。`category` 参数同上。 |

- `size` 会被约束在 1–50 之间。
- 匿名访客可访问：插件附带 `template-theme-helper-anonymous` 角色模板，把 `comments` / `tags` 两个资源以 `get`、`list` 权限聚合到匿名角色。
- **按登录态决定可见范围**（与评论插件默认行为一致）：匿名请求只统计公开文章（`visible=PUBLIC`）下的评论/标签；已登录请求则统计其可见的全部文章（含 `PRIVATE`）。这样私有文章下的评论对登录用户可见、对游客隐藏。前端用普通同源 `fetch` 即可自动携带登录态。
- 评论头像直接取 [plugin-comment-next](https://github.com/acanyo/plugin-comment-next) 按当前配置算好的 `owner.avatar`，主题侧不需要自己解析邮箱哈希或拼第三方头像地址。

### 2. 模板 finder：`themeDataFinder`

`themeDataFinder.getCategory(标识)` 可在 Thymeleaf 模板里调用，按 `metadata.name` / `slug` / `displayName` 任意一种定位分类，返回 `name` / `displayName` / `slug` / `permalink`。关键是它**包含隐藏分类**，所以主题能定位到「瞬间」这类 `hideFromList=true` 的分类。

典型用法（在主题模板里）：

```html
<th:block th:with="momCatInfo=${themeDataFinder.getCategory('moments')}, momCat=${momCatInfo.name}">
```

### 3. 全站最新评论 finder（首页右栏）

`themeDataFinder.latestComments(size)` 返回全站最新评论（不限分类），沿用与 `/comments` API 完全相同的可见性规则：登录态可见权限内全部文章（含 `PRIVATE`）下的评论，匿名态只看公开文章下的评论。同时按评论自身的 `approved` / `hidden` / 未删除过滤，并复用 next 评论插件算好的头像。

它用于替代 Halo 原生 `commentFinder.list(null, 1, n)`：原生 finder 只检查评论自身的 approved/hidden，**不检查评论所属文章是否私有**，会把私有文章下已通过的评论泄露给匿名访客。handsome 主题首页右栏已切换到该 finder。


**评论自身的可见性也随登录态变化**（与 Halo 原生 `CommentPublicQueryServiceImpl` 一致）：
- 匿名：`approved=true AND hidden=false`
- 普通登录：上述 + 自己发的评论（含被隐藏的）
- 有 `role-template-view-comments` 权限的管理员：不加 hidden/approved 限制，可见全部未删除评论

即「文章是否私有」和「评论是否被隐藏/待审」两个维度都按权限判断。


头像补全同样按登录态：匿名沿用 next 插件的 `publicOnly=true` 公开列表；登录请求改用 `publicOnly=false` 并透传当前请求的 `Authorization` 或 `Cookie` 头（覆盖 PAT 与浏览器 session 两种登录态）给 next 插件，因此管理员可见的隐藏评论也能取到 next 按配置算好的 `owner.avatar`（否则隐藏评论不在公开列表里，会退回昵称首字）。

## 兼容性

- Halo `>= 2.23.0`
- Java 21
- 构建平台：`run.halo.tools.platform:plugin:2.24.0`

## 构建

使用 Halo 主项目的 Gradle Wrapper，或任意 Gradle 9.x：

```bash
./gradlew clean jar
```

产物在 `build/libs/plugin-theme-helper-<version>.jar`，安装到 Halo 控制台的「插件」页即可。

## 许可

MIT

## 排障

若管理员浏览器登录态下右栏隐藏评论仍显示昵称首字（而非 next 插件头像），可在日志中搜索 `[theme-helper-diag]`：它会打印每次渲染的 viewer 登录态、是否携带 `Authorization`/`Cookie`、以及调用 next 插件时用的 `publicOnly` 与取回的头像数量，用于判断认证头是否正确透传。
