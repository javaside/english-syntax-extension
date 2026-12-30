import type { OfficialStatus } from "./protocol";

/** 展示只依赖脱敏快照，绝不从账号标识或模型名称推断服务。 */
export function learningStatus(s: OfficialStatus) {
  const reset = s.resetAt ? `，${new Date(s.resetAt).toLocaleString()} 重置` : "";
  const quota = s.remaining === undefined ? "" : ` · 今日剩余 ${s.remaining} 积分${reset}`;
  if (s.state === "signedOut")
    return { login: "登录免费使用", message: "未登录 · 授权后自动使用官方服务，不会自动解析。" };
  if (s.state === "refreshUnknown")
    return {
      login: "重新授权",
      message: "官方授权刷新结果未知。本机缓存仍可用。为安全起见，请联网后重新授权以恢复在线解析。",
    };
  if (s.state === "expired")
    return { login: "重新授权", message: "登录已失效。重新授权后才能解析新内容，本机缓存仍可用。" };
  if (s.state === "offline")
    return { message: "暂时无法连接官方服务。请检查网络后重试，本机缓存仍可用。" };
  if (s.serviceStatus === "NOT_CONFIGURED")
    return { message: "已登录 · 官方服务尚未开通。请联系管理员，本机缓存仍可用。" };
  if (s.serviceStatus === "PAUSED" && s.limitReason === "SUPPLIER_CHANGED")
    return {
      login: "重新授权",
      message: "官方模型供应商或接收地址已变更。请核对后重新授权，本机缓存仍可用。",
    };
  if (s.serviceStatus === "PAUSED" && s.limitReason === "SCOPE")
    return { message: "已登录 · 此账号尚未开通，请核对试用账号或联系管理员。本机缓存仍可用。" };
  if (s.serviceStatus === "PAUSED" && s.limitReason === "COOLDOWN")
    return { message: "已登录 · 保护性暂停，请一小时后再试。本机缓存仍可用。" };
  if (s.serviceStatus === "EXHAUSTED" && s.limitReason)
    return {
      message: `已登录 · ${s.limitReason === "SITE" ? "全站预算" : "个人积分"}不足${reset}。请等待重置或联系管理员，本机缓存仍可用。`,
    };
  if (s.serviceStatus === "PAUSED")
    return { message: "已登录 · 官方服务已暂停。稍后再试，本机缓存仍可用。" };
  if (s.serviceStatus === "EXHAUSTED" || s.remaining === 0)
    return { message: `已登录 · 今日额度不足${reset}。本机缓存仍可用。` };
  return { available: true, message: `已登录 · 官方服务${quota}` };
}
