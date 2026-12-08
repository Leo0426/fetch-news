# fetch-news

自托管的新闻聚合器和 RSS 阅读器。订阅精选来源或任意 RSS / Atom，统一输出标准 RSS，也可以用内置阅读器和可选的 AI 摘要阅读。

**订阅**

- 内置来源覆盖时事、AI、软件开发、设计和游戏等主题。在「订阅来源」中选好更新频率，点击「订阅并抓取」即可添加公开来源。
- 也可以添加任意 RSS / Atom 地址，或通过参数化路由订阅 GitHub 仓库发布、arXiv 分类、B 站 UP 主、Telegram 公开频道等。
- 在后台「订阅来源」点击卡片上的「已保存」篇数，可查看该来源的历史文章。暂停订阅后仍可查看，返回时保留目录筛选。
- 每个来源都输出标准 RSS 2.0（`?format=json` 输出 JSON），可以接入任何 RSS 阅读器。

**阅读**

- **今日速览**：默认首页，按来源分组展示带封面、摘录和已读/收藏状态的卡片。访问根地址 `/` 会进入 `/reader`。
- 在登录页、阅读器、文章页或管理后台的「主题」菜单中，可切换「跟随系统」（默认）、「浅色」、「护眼」和「夜间」。当前浏览器会记住选择，并同步到已打开的标签页。
- **每日简报**：按主题汇总当天全部报道，同标题报道折叠展示，可翻看历史日期。宽屏自动排列更多列，每列独立滚动，分类标题保持可见；聚焦后也可用方向键或 `Page Up` / `Page Down` 翻页。
- **站内阅读**：保留已保存正文的图片、图注和排版，图片随屏幕宽度缩放并按需加载。可调字号、收藏，文末可按当前筛选顺序连续读下一篇。返回时恢复筛选条件和列表位置。
- **图片识别**：RSS 优先读取完整正文，支持懒加载图片、`srcset`、`picture` 和备用图片。没有封面时从正文提取，启动时也会为历史文章补齐可识别的封面；原文没有提供图片地址时不会生成占位图。
- **收藏与搜索**：可以搜索已保存的标题、正文与摘要。点击「关注此搜索」后，可从「我关注的话题」重开搜索，按文章首次抓取时间查看最新匹配。关注列表跟随账户。
- 键盘操作：`j` / `k` 上下移动，`o` 打开，`b` 收藏，`r` 标为已读。

**AI**（可选，默认关闭）

- **摘要**：在文章上点「AI 摘要」即可生成，你点的任务优先于后台任务处理。也可以为个别来源开启自动摘要，每次抓取最多为 5 篇新文章生成。
- **必知 / 精选**：AI 每个主题每天最多挑 3 篇「必知」（重大、影响面广）和 3 篇「精选」（有深度、值得细读），并附上理由。点「准 / 不准」反馈后，之后的挑选会参考你的判断。
- 支持 Ollama、OpenAI Chat Completions / Responses、Anthropic 和 Gemini。每个模型可以独立设置输出额度、推理和采样参数，并在启用前测试实际生成。详见 [AI 平台配置](docs/ai-platforms.md)。

**推送与日报**

- **飞书推送**：新文章按来源即时推送，或按主题定时推送摘要。
- **精选日报**在启用 AI 后每天北京时间 08:00 自动生成，汇总前一天的文章并合并同一事件的报道。打开时默认显示最近一期已发布的日报，也可以按日期回看。管理员可以生成新版本或恢复已暂停的任务。[精选日报说明](docs/radar.md)

**账户与登录**

- 支持用户名密码和访问令牌登录。升级前已有账户可在登录页选择「访问令牌」，使用原令牌登录，再到「我的账户」设置密码。
- 自托管实例可通过 `FETCH_NEWS_OIDC_CONFIG` 启用统一认证。配置完成后，HTTPS 登录页会在表单下方显示「使用统一账号登录」。配置 JSON 包含 `issuer`、`redirectUri`、`clientId`、`clientSecret`。登记 OAuth 客户端时使用精确的 `/login/sso/callback` 地址，配置 PKCE S256，并在 ID token 中包含已验证邮箱标记及该客户端的角色。生产客户端是 `fetch-news-web`。
- 配置好 [Keycloak 认证接口](docs/native-auth.md) 后，可启用 `FETCH_NEWS_OIDC_NATIVE=true`。原表单使用统一账号密码，已设置身份验证器的用户继续在同一页输入验证码。此模式停用本地密码登录和密码管理。独立统一认证入口仍可用于注册、找回密码及处理账户验证。
- 管理员核对归属后，将中心 subject 映射到同一只读挂载目录的 `bindings.json` 中的本地账户 ID，原收藏与阅读状态继续按该 ID 保存。中心 `login + member` 可阅读及维护个人状态，`login + admin` 可使用管理功能。初始账号仍有成员账户维护的业务限制。
- `FETCH_NEWS_OIDC_ENROLLMENT=true` 启用自动开户。已验证邮箱且具备 Fetch News 普通成员权限的统一账号首次登录时，服务会自动创建成员并保存绑定。可以通过 Keycloak 默认组给新注册用户分配普通成员权限。已有手动绑定继续保留，未绑定的管理员仍需手动绑定。
- 已绑定账户进入持久中心管理。服务端每次读取绑定，至多缓存 60 秒的中心权限。会话最长 8 小时，中心角色或登录权变更可在现有会话中生效。中心不可达且缓存到期时需要重新登录。已绑定账户的本地密码、旧 Cookie 和令牌登录关闭，原 RSS key 和 Basic/Bearer 保留 GET/HEAD 馈送访问。未迁移账户可继续使用访问令牌。
- 每个账户都可以为不同设备或应用创建多个命名令牌，分别撤销。用同一账户登录的设备共享收藏、已读和精选反馈。
- 初始管理员 `admin` 可在后台「用户管理」中创建或停用成员、管理令牌，以及查看和修改各账户的阅读记录。本地密码模式下也可重置成员密码。

管理后台位于 `/index`，也可从阅读页的「账户与管理」进入。

## 本地运行

安装 Java 25 后，在仓库根目录运行：

```sh
./gradlew bootRun
```

打开 [本地登录页](http://localhost:8080/login)，选择「访问令牌」并输入首次启动时日志中的管理员令牌。登录后可在「账户与管理 → 订阅来源」添加来源。

运行 Java 测试、构建 JAR 和运行前端脚本测试：

```sh
./gradlew test bootJar
node --test src/test/js/*.test.cjs
```

## 信息源

完整目录、介绍和推荐更新频率都在后台「订阅来源」页。下面按主题列出代表来源：


| 主题   | 代表来源                                                                |
| ---- | ------------------------------------------------------------------- |
| 时事要闻 | BBC News、The Guardian、联合国新闻中文、香港电台、中新网、新华网、央视新闻                     |
| AI   | OpenAI、Google Research、Hugging Face 与 Transformers 版本发布      |
| 科技资讯 | 阮一峰、Solidot、少数派、36氪、Hacker News、TechCrunch、WIRED、Hackaday           |
| 软件开发 | GitHub Changelog、Cloudflare、Martin Fowler、Netflix TechBlog、InfoQ 中文 |
| 网络安全 | Google Security、Krebs on Security、Schneier on Security              |
| 财经商业 | 欧洲央行博客、美联储 FEDS Notes、中新网财经                                         |
| 科学   | NASA、Quanta Magazine、Science News、Carbon Brief、NOAA、arXiv           |
| 健康医学 | KFF Health News、STAT                                                |
| 人文社会 | Aeon、Psyche、JSTOR Daily、Our World in Data、Pew Research              |
| 设计艺术 | Smashing Magazine、Colossal、Aperture、Dezeen、ArchDaily                |
| 游戏   | Godot、Factorio Friday Facts、机核、游研社                                  |
| 关注动态 | B 站 UP 主与关注动态、X 用户时间线、Telegram 公开频道                                 |


可以在路由设置里为来源换一个主题。没有现成路由的网站，用通用路由 `/rss` 加上 `feedUrl` 即可挂载任意 RSS / Atom 源。

在「订阅来源」搜索 `NewsNow` 可以找到微博热搜、财联社电报、V2EX 最新分享等来源。条目保留来源标题和原文链接，按需订阅。
如果你运行了自己的 [NewsNow](https://github.com/newsnext/newsnow) 服务，在 Fetch News 的运行环境中设置
`FETCH_NEWS_NEWSNOW_URL` 为其根地址，例如 `http://newsnow:4444`。默认使用 NewsNow 的公共 API。

**需要凭据的来源**：在后台「凭据配置」页保存，或在 `docker-compose.yml` 中设置环境变量。


| 来源                 | 需要的凭据                                         |
| ------------------ | --------------------------------------------- |
| B 站公开路由（UP 主视频、动态） | `BILIBILI_COOKIE`，只需 `buvid3` 和 `buvid4`，不用登录 |
| B 站关注动态            | `BILIBILI_COOKIE_<你的 UID>`，已登录账号的 Cookie      |
| X（Twitter）         | `TWITTER_COOKIE`，需包含 `auth_token` 和 `ct0`     |


X 和 B 站的接口可能因登录过期、限流或风控而失效。Telegram 频道读取公开网页预览，不需要登录或 Bot Token。

- [AGENTS.md](AGENTS.md)：包结构、新增路由的步骤和代码约定。
- [CONTEXT.md](CONTEXT.md)：领域术语和数据流。
- [docs/adr/](docs/adr/)：架构决策记录。
