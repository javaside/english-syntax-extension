# 本机 GitHub 登录

采用已批准的同代码方案：正式 Server jar 在宿主机运行，local profile 只改回环、Cookie、OAuth 应用和数据源配置。拒绝复用 Demo 或另建登录服务，避免共享身份、测试入口或分叉协议。独立 Compose 项目只运行数据库与 Redis；18765 占用即退出。OAuth 凭据只给 JVM，插件和生产默认安全策略不变。

网页和插件共用登录页，按实际可用渠道呈现。GitHub state 一次消费、S256、仅数字 id；错误可重试，成功恢复原授权或进入账号。仅测试通过回环替代 GitHub，禁止真实外发。
