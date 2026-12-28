import { defineConfig } from "vite";
import webExtension from "vite-plugin-web-extension";

export default defineConfig({
  // 本地假服务 E2E 不访问远程 manifest schema；发布构建保留插件校验。
  plugins: [webExtension({ skipManifestValidation: process.env.SYNTAX_OFFLINE_E2E === "1" })],
  // modulePreload 关闭:扩展页面加载的是本地 chrome-extension:// 资源,预加载没有
  // 收益,反而触发 Chrome "cross-world extension resource mismatch / preload not
  // used" 控制台警告。
  build: { sourcemap: true, target: "chrome120", modulePreload: false },
});
