import type { OfficialStatus } from "./protocol";

export const CONSENT_NOTICE =
  "请在官网账号页确认数据处理，再回到扩展点击「重新检查」。本机缓存仍可用。";
export function requiresConsent(code: unknown) {
  return code === "CONSENT_REQUIRED" || code === "SUPPLIER_CHANGED";
}

export function quotaLimit(s: OfficialStatus) {
  if (s.serviceStatus === "EXHAUSTED" && s.limitReason === "SITE") return "平台共享额度不足";
  if (
    (s.remaining !== undefined && s.remaining <= 0) ||
    (s.serviceStatus === "EXHAUSTED" && s.limitReason === "PERSONAL")
  )
    return "个人积分不足";
  return s.serviceStatus === "EXHAUSTED" ? "今日额度不足" : undefined;
}

/** 展示只依赖脱敏快照，绝不从账号标识或模型名称推断服务。 */
export function learningStatus(s: OfficialStatus) {
  const reset = s.resetAt ? `，${new Date(s.resetAt).toLocaleString()} 重置` : "";
  const quota = s.remaining === undefined ? "" : ` · 今日剩余 ${s.remaining} 积分${reset}`;
  if (s.state === "signedOut")
    return { login: "登录免费使用", message: "未登录 · 授权后自动使用官方服务，不会自动解析。" };
  if (s.state === "refreshUnknown")
    return {
      login: "重新授权",
      message: "暂时无法确认登录状态。请联网后重新授权，恢复在线解析。本机缓存仍可用。",
    };
  if (s.state === "expired")
    return { login: "重新授权", message: "登录已失效。重新授权后才能解析新内容，本机缓存仍可用。" };
  if (s.state === "offline")
    return { message: "暂时无法连接官方服务。请检查网络后重试，本机缓存仍可用。" };
  if (s.serviceStatus === "NOT_CONFIGURED")
    return { message: "已登录 · 官方服务尚未开通。请联系管理员，本机缓存仍可用。" };
  if (s.serviceStatus === "PAUSED" && requiresConsent(s.limitReason))
    return { accountAction: "去账号页确认数据处理", message: CONSENT_NOTICE };
  if (s.serviceStatus === "PAUSED" && s.limitReason === "SCOPE")
    return {
      message: "已登录 · 此账号尚未开通官方服务，请核对登录账号或联系管理员。本机缓存仍可用。",
    };
  if (s.serviceStatus === "PAUSED" && s.limitReason === "COOLDOWN")
    return { message: "已登录 · 此账号的在线解析已暂停，请一小时后再试。本机缓存仍可用。" };
  if (s.serviceStatus === "PAUSED")
    return { message: "已登录 · 官方服务已暂停。稍后再试，本机缓存仍可用。" };
  const limit = quotaLimit(s);
  if (limit) return { message: `已登录 · ${limit}${quota || reset}。请等待重置，本机缓存仍可用。` };
  return { available: true, message: `已登录 · 官方服务${quota}` };
}
