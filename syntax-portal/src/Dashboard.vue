<script setup lang="ts">
import type { Overview } from './api'
defineProps<{ data: Overview }>()
const scopes = { EMERGENCY:'紧急全停', PAUSED:'已暂停', TRIAL:'仅本人试用', TRIAL_UNAVAILABLE:'原试用范围不可用（试用身份已变化）', OPEN:'所有授权账号' }
const steps = {
  CHECK_REDIS:['限流服务不可用','请部署者恢复 Redis 连接，然后刷新检查。'],
  SET_MODEL:['尚未设置模型','请在模型管理中新增兼容模型并保存凭据。保存不会产生费用。'],
  DRAFT:['模型草稿待验证','密钥已保存。试解析并确认启用前，草稿不会用于学习请求。'],
  CHECK_LEDGER:['账本配置不完整','请部署者检查账本摘要密钥，然后刷新检查。'],
  SET_POLICY:['需要核对积分与预算','请设置每人积分、全站预算和请求限流。首次保存保持暂停。'],
  SET_SCOPE:['已验证模型','请在积分与预算发布默认模型和任务分配，再核对服务范围。启用付费请求需要单独确认。'],
  RUN_TEST:['尚未试解析','下一步是试解析，确认模型能正常响应。请先暂停普通请求。']
}
const labels = {database:'数据库',redis:'限流服务（Redis）',model:'模型',ledger:'账本密钥',limits:'请求限流',policy:'积分与预算策略',trial:'试解析'}
const statuses = {VERIFIED:'验证通过',DRAFT:'草稿待验证',AVAILABLE:'可用',UNAVAILABLE:'连接异常',MISSING:'未设置',CONFIGURED:'已配置',INCOMPATIBLE:'配置不兼容',NOT_RUN:'尚未进行'}
const availability={AVAILABLE:'当前可尝试解析。限流时请减少并发，稍后再试。',NOT_CONFIGURED:'服务未开通，请核对下方配置。',PAUSED:'已暂停或依赖不可用，请检查服务范围与限流服务。',SCOPE:'不在试用范围内，请暂停后重新确认账号。',COOLDOWN:'连续中断，保护性暂停，请一小时后再试。',SITE:'全站预算不足，请核对占用并等待重置。',PERSONAL:'个人积分不足，请等待重置。'}
const amounts = {used:'已用',reserved:'预留',limit:'每日上限'}
</script>

<template>
  <h1>服务概览</h1>
  <p>已保存的服务范围：<b>{{ scopes[data.scope] }}</b>。实际可用性还取决于配置和试解析结果。</p>
  <p v-if="data.availability">本人插件：{{ availability[data.availability] }}</p>
  <section class="step">
    <template v-if="data.nextAction==='SET_MODEL' && data.checks.model==='DRAFT'"><h2>{{ steps.DRAFT[0] }}</h2>{{ steps.DRAFT[1] }}</template>
    <template v-else><h2>{{ steps[data.nextAction][0] }}</h2>{{ steps[data.nextAction][1] }}</template>
    <div class="actions"><a href="/manage/requests">最近调用</a><a href="/manage/models">模型管理</a><a href="/manage/quota">积分与预算</a><a v-if="data.nextAction==='RUN_TEST'" href="/manage/test">试解析</a></div>
  </section>
  <div class="columns">
    <section><h2>开通检查</h2><dl>
      <div v-for="(label,key) in labels" :key="key">
        <dt>{{ label }}</dt><dd :class="{ok:['AVAILABLE','CONFIGURED'].includes(data.checks[key])}">{{ statuses[data.checks[key]] }}</dd>
      </div>
    </dl></section>
    <section><h2>今日全站预算</h2><small>人民币（元） · 每日 00:00 UTC 重置</small><dl class="money">
      <div v-for="(label,key) in amounts" :key="key"><dt>{{ label }}</dt><dd>{{ data.budget[key] ?? '未设置' }}</dd></div>
    </dl><small>预留尚未结算。已用可能含未知费用的上界暂记，不是供应商实扣。</small></section>
  </div>
</template>
