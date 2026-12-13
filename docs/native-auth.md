# Fetch News 表单接入统一认证

`FETCH_NEWS_OIDC_NATIVE=true` 复用 `FETCH_NEWS_OIDC_CONFIG` 中的 OIDC 客户端。公开 HTTPS 登录页向 Fetch News 提交表单，后端通过 Basic 客户端认证调用 Keycloak 的 `POST /realms/<realm>/native-auth/challenge`，再用授权码和 PKCE S256 换取令牌。浏览器收到 Fetch News 的会话 Cookie。客户端权限和已绑定的账户决定登录资格。

## 构建 Keycloak 26.8.2 扩展

使用 Phase Two [Native Auth 0.6.0](https://github.com/p2-inc/keycloak-native-apps/releases/tag/0.6.0)（源码提交 `c02eaaa4161b08c69ca0ab6efcf668ed6517a409`）。发布包 `keycloak-native-auth-providers-0.6.0.zip` 的 SHA-256 为 `b09786c9341903e75568a5cd609af7937c72b49d69f0d800813e5c7f7d9e8fef`。

在上游源码目录应用 [26.8.2 补丁](native-auth-keycloak-26.8.2.patch)。将发行包中的 JAR 放入 `providers/`，将目标 Keycloak 镜像中 `/opt/keycloak/lib/lib/main` 和 `/opt/keycloak/lib/lib/boot` 下的 JAR 放入 `server-api/`（两目录可位于源码目录外）。从包含这两个目录的位置运行以下命令，其中 `sources` 指向已打补丁的源码目录下 `keycloak-native-auth/native-auth-endpoint/src/main/java/io/phasetwo/keycloak/nativeauth/endpoint`。

```sh
javac --release 21 -cp 'server-api/*:providers/*' -d patched \
  "$sources/ChallengeFlowDriver.java" "$sources/CodeIssuer.java"
jar --update --file providers/native-auth-endpoint.jar -C patched .
```

从当前 Keycloak 镜像派生新镜像。将 `native-auth-core.jar`、`native-auth-authenticators.jar`、`native-auth-endpoint.jar`、`native-auth-required-actions.jar` 和 `native-auth-otp-sender.jar` 放入 `/opt/keycloak/providers/`。沿用原镜像的数据库、相对路径、健康检查和 provider 选项运行 `kc.sh build`。

## 配置 Fetch News 客户端

在现有 realm 新建 `fetch-news-native` Basic flow，执行顺序如下。

| 执行项 | Requirement |
| --- | --- |
| `native-username` | REQUIRED |
| `native-password` | REQUIRED |
| `fetch-news-native-totp` Basic 子流程 | CONDITIONAL |
| ↳ `conditional-user-configured` | REQUIRED |
| ↳ `native-totp` | ALTERNATIVE |

在 Fetch News 的机密客户端配置 `native-auth.enabled=true`、`native-auth.confidential-backend=true` 和 `native-auth.flow-alias=fetch-news-native`。保留标准授权码流程、精确回调地址与 PKCE S256。Direct Access Grants 保持关闭。Realm 的独立登录页继续使用 Browser flow。

如果通过反向代理连接 Keycloak，将新增的转发规则限定到对应 realm 的 `POST /native-auth/challenge`，并要求 HTTP Basic 认证。密钥只供应用后端使用。验证错误密码、验证码重试、缺少应用密钥、已绑定成员权限和独立入口后，再启用应用开关。回退时先撤销应用开关，再移除接口转发和这三个客户端属性，最后恢复原 Keycloak 镜像。

## 新注册账号自动绑定

在入驻使用的 realm 启用邮箱验证，创建 `fetch-news-signups` 组，只映射 Fetch News 客户端的 `login` 和 `member` 角色，再加入 Default Groups。新注册账号从该组取得角色，Fetch News 校验邮箱后才允许登录。已有账号可按原有流程单独授权。

设置 `FETCH_NEWS_OIDC_ENROLLMENT=true` 后，取得成员权限且邮箱已验证的账号在首次成功认证时开户。绑定保存在 Fetch News 自己的数据库中，以统一认证签发者和 subject 为键。停用或删除本地成员可阻止其继续登录。要从认证中心撤销默认组提供的权限，将该成员从组移除，并检查是否还有单独授权。回退时可先从 Default Groups 移除该组，再关闭应用的自动开户开关。现有成员、绑定和阅读记录可以继续保留。
