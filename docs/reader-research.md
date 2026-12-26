# RSS 阅读器核心能力对照

2026-12-26 · 项目基线 [`e9c0722`](https://github.com/Leo0426/fetch-news/tree/e9c0722f69f28bb75ee7915507a702bc460b3ac7)

**先让管理员能把订阅带进来，再让读者找回速览之外的未读文章。** 基线已有
[OPML 导出][account]，但[订阅后台][subscribe]一次只接收一个地址。读者打开[今日速览][reader]，
即使切到最长的七天，也只能在[最近 500 篇][queries]里[筛选未读][filter]。
例如，最近 500 篇都已读而第 501 篇未读时，当前页面可以显示未读为零。

下表依据四款产品的官方资料和基线源码，比较读者可以完成的操作。只列官方明确说明的能力，
不推断其他产品缺少该功能，也不假设各付费方案都开放。项目状态记录调研时点，后续交付以关联 PR 为准。

## 从订阅到阅读

| 用户任务 | 同类产品如何处理 | fetch-news 基线与建议 |
| --- | --- | --- |
| 迁移订阅 | [FreshRSS][fresh-opml] 和 [Miniflux][mini] 都支持 OPML 导入、导出。[NewsBlur][blur-import] 还保留嵌套目录，跳过已经订阅的站点。 | **部分具备。** [账户导出][account]提供本实例的订阅链接。[后台][subscribe]只支持单条新增。优先补管理员批量预览、去重与确认导入。 |
| 只知道网站首页时添加订阅 | [FreshRSS][fresh-add] 能发现网页标准声明的源，[Miniflux][mini] 支持从网站地址查找源。 | **缺少自动发现。** 有[内置目录][readme]和[手填 RSS / Atom 地址][service]，通用路由将响应交给 [XML 解析器][parser]。可单独增加候选地址选择，保留手动入口。 |
| 按来源清理未读 | [FreshRSS][fresh-view] 显示来源及分类的未读数，可按源标为已读。[状态过滤器][fresh-filter]支持组合已读状态与收藏。 | **部分具备。** [速览][filter]有已读、未读和收藏切换。[本页全部已读][index]明确包含筛选隐藏项。建议提供独立的跨日期未读入口，明确区分本页与整个来源。 |
| 翻看历史文章 | [NewsBlur][blur-search] 可在单个源、文件夹、收藏或全部内容中检索。[FreshRSS][fresh-filter] 支持按首次发现日期过滤。 | **部分具备。** [每日简报][reader]可按日期查看，[管理后台][admin-items]能按源翻页。普通读者的[历史搜索][search]要求关键词，只展示前 100 个匹配。建议支持无关键词浏览、按源筛选及稳定翻页。 |
| 保存搜索并再次运行 | [FreshRSS][fresh-query] 保存查询条件，重开时重新求值。[NewsBlur][blur-search] 可将搜索保存为持续跟踪的订阅。 | **基础能力已有。** [搜索][search]支持按相关性或最近收录排序，[关注话题][state]按账户保存关键词。若扩展组合筛选，需明确保存哪些条件。 |
| 稍后读和整理收藏 | [Inoreader][ino-later] 的稍后读可按进度筛选、归档和恢复。[NewsBlur][blur-tags] 支持为收藏打自定义标签、按标签浏览。 | **部分具备。** [收藏夹][bookmarks]显示来源、收藏时间和已读状态，[存储层][state]按账户保存。可先提供未读筛选和个人标签，保留无本地正文的[热点收藏][hot]。 |
| 过滤噪声 | [Miniflux][mini] 支持全局和单源的保留、排除条件。[Inoreader][ino-filter] 支持标题、正文、作者、URL 等条件，并可用[规则][ino-rules]执行打标签或标已读等动作。 | **缺少个人持久过滤规则。** [速览标题筛选][filter]作用于当前页面，[简报折叠][briefing]合并符合条件的同标题报道。建议先做可撤销的个人隐藏条件，避免影响共享文章库。 |
| 用键盘快速处理文章 | [Miniflux][mini-keys] 用 `?` 查看快捷键，[NewsBlur][blur-search] 支持键盘进入搜索。 | **已有。** [前端脚本][keys]支持 `j/k` 移动、`o` 打开、`i` 站内阅读、`b` 收藏、`r` 切换已读、`/` 搜索和 `?` 帮助。新页面应沿用按键习惯。 |
| 接入其他订阅格式 | [Miniflux][mini] 可读 RSS、Atom 和 JSON Feed 1.0 / 1.1。 | **可扩展。** [上游解析][parser]支持 RSS 和 Atom。[现有 JSON 输出][json]使用 `link`、`description` 等字段，未提供 [JSON Feed 1.1][json-spec] 要求的 `version` 和条目 `id`。若增加标准格式，保留原接口。 |

## 建议先验收的两条路径

### 管理员导入其他阅读器的订阅

1. **先预览。** 按 [OPML 2.0 规范][opml]遍历嵌套的 `outline`，以 `xmlUrl` 作为订阅地址，
   `htmlUrl` 只表示站点。展示可导入、重复和无效条目及原因。预览期间不保存配置、不向站点发请求。
2. **只导入订阅信息。** [FreshRSS 扩展][fresh-opml]还可以携带抓取规则和远端目录。建议忽略这些扩展，
   禁止外部实体与 DTD，限制上传大小和嵌套深度。解析约束见 [Java 25 XML 处理指南][jaxp]。
3. **确认后再保存。** 沿用[单条新增][service]的名称和地址校验，重复导入不覆盖已有调度、主题或别名。
   新来源默认暂停，由管理员选择何时开始抓取。[账户导出][account]在开启认证后可含个人 RSS 密钥，
   应阻止将这类链接写入共享配置。[后台权限][auth]同样适用于导入入口。

### 读者找回七天以前或第 501 篇之后的未读文章

1. **先筛选，后分页。** 在[文章查询][queries]中按[当前账户的已读和收藏记录][state]筛选，
   再按首次收录时间和稳定的文章 ID 排序。验证同批同一时间戳的文章翻页无重复、无遗漏。
2. **保持阅读连续。** 复用[阅读卡片][cards]和[站内返回路径校验][nav]。进入文章再返回时，
   保留来源、阅读状态和分页位置。读者甲标为已读后，读者乙看到的结果应保持不变。
3. **明确操作范围。** 无关键词也能浏览旧文。若新增批量操作，按钮应说明影响当前页、可见条目还是整个来源，
   并保留原有[本页全部标为已读][index]的含义。

前两项覆盖订阅迁移与日常阅读，均可复用[现有订阅配置][service]或[个人阅读状态][state]。
之后建议优先验证网页发现和收藏筛选。个人规则需先决定作用于哪些页面、如何查看被隐藏的文章，
以及是否改变未读数，再决定是否引入自动动作。

## 需要单独决定的边界

- [HTML 标准][html]规定了 `rel="alternate"` 搭配 RSS 或 Atom 类型的自动发现方式。
  建议仅列出网页明确声明的候选，由管理员选择。没有声明时继续允许[直接填入订阅地址][service]。
- [Inoreader][ino-later] 将主动保存后归档的文章与订阅历史分开。这里的“历史浏览”指查询[已入库文章][queries]。
  增加个人归档、自动清理历史或公开分享收藏均应另行决定，避免改变现有[个人阅读状态][state]的含义。
- [项目现有的 AI 摘要、必知与精选][readme]均可选。建议让迁移、未读浏览与个人筛选在关闭 AI 时完整可用。

## 本轮实现与验收

以下操作对应各实现分支。合并后可关闭 AI，使用管理员和两个普通账户分别验收。
同一篇文章由两个账户打开时，应能各自决定是否收藏、标为已读或隐藏。

| 用户任务 | 如何验证 | 改动 |
| --- | --- | --- |
| 迁移订阅 | 在「订阅来源 → 导入 OPML」上传带嵌套目录和重复项的文件。先取消，确认没有新配置。再勾选有效项并指定分类，确认后检查新增来源均已暂停。 | [PR #21](https://github.com/Leo0426/fetch-news/pull/21) |
| 发现订阅 | 在「添加 RSS 订阅」输入有多个订阅声明的网页。查找后选择候选，检查表单回填。网页没有声明时仍能手填。 | [PR #29](https://github.com/Leo0426/fetch-news/pull/29) |
| 按来源清理未读 | 选择单个来源和「未读」，清空其他条件。超过一页时先预览，再取消或确认。核对跨页篇数，隐藏项和打开列表后到达的文章应保持未读。 | [PR #23](https://github.com/Leo0426/fetch-news/pull/23)、[PR #42](https://github.com/Leo0426/fetch-news/pull/42) |
| 翻看历史文章 | 在「搜索」留空关键词点「查看」。用「全部未读」找出七天前和第 501 篇以后的文章，按首次收录日期筛选。翻到第二页查看详情并返回，检查筛选和位置。 | [PR #23](https://github.com/Leo0426/fetch-news/pull/23)、[PR #35](https://github.com/Leo0426/fetch-news/pull/35) |
| 重开查询 | 在「我的筛选」保存来源、日期、收藏状态和排序。新增符合条件的文章后重开，从第一页看到当前结果。「关注此搜索」只保存关键词。 | [PR #36](https://github.com/Leo0426/fetch-news/pull/36) |
| 整理收藏 | 给普通文章及没有本地正文的热点收藏打标签。组合标签和未读条件翻页，编辑或清空标签，确认收藏时间不变。 | [PR #25](https://github.com/Leo0426/fetch-news/pull/25)、[PR #38](https://github.com/Leo0426/fetch-news/pull/38) |
| 过滤噪声 | 在「个人隐藏规则」按标题、来源或两者组合隐藏。速览、简报不再显示，历史和收藏仍可找到，移除规则后恢复。 | [PR #27](https://github.com/Leo0426/fetch-news/pull/27) |
| 键盘连续阅读 | 用 `j` / `k` 选文章，`i` 站内阅读，返回后按 `/` 聚焦搜索框，用 `?` 查看帮助。输入文字时不会触发阅读快捷键。 | [PR #23](https://github.com/Leo0426/fetch-news/pull/23) |
| 交换订阅内容 | 添加 JSON Feed 1.0 / 1.1，检查有实际文章网址的条目。对同一路由分别请求默认 RSS、旧版 `?format=json` 和标准 `?format=jsonfeed`。 | [PR #31](https://github.com/Leo0426/fetch-news/pull/31)、[PR #32](https://github.com/Leo0426/fetch-news/pull/32)、[PR #40](https://github.com/Leo0426/fetch-news/pull/40) |

### 数据量增加后的取舍

- [历史查询对照](https://github.com/Leo0426/fetch-news/pull/23#issuecomment-8088142784)使用 5 万篇文章、70 个来源和 4 万条已读记录。
  相较具有相同功能的早期查询，增加两个索引后，未读首页的 101 条查询中位数从 66.75 ms 降到 1.81 ms，
  来源未读统计从 66.09 ms 降到 23.38 ms。SQLite 已用页从 77.4 MiB 增到 79.9 MiB，约多占 2.5 MiB。
- [按页读取个人状态](https://github.com/Leo0426/fetch-news/pull/35#issuecomment-8088143439)只核对本页的 500 个链接。
  在 4 万条已读和 1 万条收藏下，两项中位数分别从 16.77 ms 降到 0.68 ms、从 5.01 ms 降到 0.70 ms。
  这项改动没有新增索引或表。
- [收藏页配对复测](https://github.com/Leo0426/fetch-news/pull/38#issuecomment-8088575847)在本机交替访问分页前和整合后的版本。
  5,000 条收藏首屏只渲染 100 条，未压缩响应从 13,257,842 字节降到 286,864 字节，减少 97.8%。
  这是单次响应的节省，数据库仍保留全部收藏。

这些测量使用本机合成数据。前两项计查询与结果处理，收藏页计完整回环 HTTP 响应。
实际耗时随负载、正文长度和硬件而变，尚未用生产数据或 NAS 测量。

### 审阅顺序与使用边界

1. 先审已有的 [PR #16](https://github.com/Leo0426/fetch-news/pull/16) 及本轮的 [PR #21](https://github.com/Leo0426/fetch-news/pull/21)、[PR #23](https://github.com/Leo0426/fetch-news/pull/23)、[PR #25](https://github.com/Leo0426/fetch-news/pull/25)、[PR #27](https://github.com/Leo0426/fetch-news/pull/27)、[PR #31](https://github.com/Leo0426/fetch-news/pull/31)、[PR #32](https://github.com/Leo0426/fetch-news/pull/32)、[PR #35](https://github.com/Leo0426/fetch-news/pull/35)。建议在 [PR #31](https://github.com/Leo0426/fetch-news/pull/31) 后审 [PR #29](https://github.com/Leo0426/fetch-news/pull/29)，以便发现的 JSON Feed 可直接解析。
2. [PR #36](https://github.com/Leo0426/fetch-news/pull/36) 基于 [PR #23](https://github.com/Leo0426/fetch-news/pull/23)。[PR #38](https://github.com/Leo0426/fetch-news/pull/38) 依赖 [PR #25](https://github.com/Leo0426/fetch-news/pull/25) 与 [PR #35](https://github.com/Leo0426/fetch-news/pull/35)。[PR #40](https://github.com/Leo0426/fetch-news/pull/40) 统一 [PR #16](https://github.com/Leo0426/fetch-news/pull/16)、[PR #21](https://github.com/Leo0426/fetch-news/pull/21)、[PR #29](https://github.com/Leo0426/fetch-news/pull/29)、[PR #31](https://github.com/Leo0426/fetch-news/pull/31)、[PR #32](https://github.com/Leo0426/fetch-news/pull/32) 的链接处理。
   [PR #42](https://github.com/Leo0426/fetch-news/pull/42) 包含 [PR #23](https://github.com/Leo0426/fetch-news/pull/23)、[PR #27](https://github.com/Leo0426/fetch-news/pull/27) 和 [PR #36](https://github.com/Leo0426/fetch-news/pull/36) 的改动。先合入这些依赖，最后更新使用文档。
3. [跨页操作](https://github.com/Leo0426/fetch-news/pull/42)只接受当前账户五分钟内的一次性确认。文章集合变化会要求重新预览，成功后没有批量撤销。
   只想处理当前页时，使用「本页全部标为已读」。历史页保留被隐藏的文章，操作前请核对列表。
4. [网页发现](https://github.com/Leo0426/fetch-news/pull/29)逐跳检查地址，连接时未固定 DNS 解析结果。[链接检查](https://github.com/Leo0426/fetch-news/pull/40)覆盖结构化 URL 中可识别的凭据字段，
   不扫描任意正文和 HTML。导入前仍应剔除私人订阅链接。
5. 本轮保留[个人隐藏](https://github.com/Leo0426/fetch-news/pull/27)的可逆性。自动删除共享历史、归档、公开分享和按规则自动修改阅读状态不在本次实现范围。

[account]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/auth/AuthResource.java
[admin-items]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/admin/AdminItemsResource.java
[auth]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/auth/AuthFilter.java
[bookmarks]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/resources/templates/reader/bookmarks.html
[briefing]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/reader/BriefingSection.java
[cards]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/reader/ReaderItems.java
[filter]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/resources/static/reader.js
[hot]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/reader/HotResource.java
[index]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/resources/templates/reader/index.html
[json]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/core/JsonRenderer.java
[keys]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/resources/static/reader-page.js
[nav]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/reader/ArticleNavigation.java
[parser]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/support/FeedParser.java
[queries]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/store/ItemQueries.java
[reader]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/reader/ReaderResource.java
[readme]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/README.md
[search]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/reader/ReaderSearchResource.java
[service]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/subscriptions/SubscriptionService.java
[state]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/store/ReadingState.java
[subscribe]: https://github.com/Leo0426/fetch-news/blob/e9c0722f69f28bb75ee7915507a702bc460b3ac7/src/main/java/app/admin/SubscriptionResource.java
[blur-import]: https://www.newsblur.com/features/import
[blur-search]: https://www.newsblur.com/features/search
[blur-tags]: https://www.newsblur.com/features/saved-stories
[fresh-add]: https://freshrss.github.io/FreshRSS/en/users/04_Subscriptions.html
[fresh-filter]: https://freshrss.github.io/FreshRSS/en/users/10_filter.html
[fresh-opml]: https://freshrss.github.io/FreshRSS/en/developers/OPML.html
[fresh-query]: https://freshrss.github.io/FreshRSS/en/users/user_queries.html
[fresh-view]: https://freshrss.github.io/FreshRSS/en/users/03_Main_view.html
[html]: https://html.spec.whatwg.org/multipage/links.html#rel-alternate
[ino-filter]: https://www.inoreader.com/features/filters
[ino-later]: https://www.inoreader.com/features/read-later
[ino-rules]: https://www.inoreader.com/features/rules
[jaxp]: https://docs.oracle.com/en/java/javase/25/security/java-api-xml-processing-jaxp-security-guide.html
[json-spec]: https://www.jsonfeed.org/version/1.1/
[mini]: https://miniflux.app/features.html
[mini-keys]: https://miniflux.app/docs/keyboard_shortcuts.html
[opml]: https://2005.opml.org/spec2.html
