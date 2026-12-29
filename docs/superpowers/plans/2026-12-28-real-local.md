# 本机 GitHub 登录实施计划

依据 ../specs/2026-12-28-real-local-design.md，单人执行，JDK 21、Spring、PostgreSQL。

- [x] 在 server 的 LocalLoginTest 先跑红：缺配置、取消重放、失败、过期、直接登录、Chrome 与 IDEA 回调及换票。测试端核对 verifier 和 state，禁止跟随外部跳转。
- [x] 在 LoginController、GithubLogin、邮件可用性和 login.html 实现，补 application-local.properties；复跑并检查生产 Cookie 与绑定测试。
- [x] deploy/real-local.sh 配合独立 Compose，先验端口，再离线构建、启动。验证冲突无副作用、离线 test bootJar，更新架构文档并中文提交。
