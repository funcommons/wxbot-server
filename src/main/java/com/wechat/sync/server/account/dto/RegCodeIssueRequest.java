package com.wechat.sync.server.account.dto;

/**
 * {@code reg_code.issue} 的入参（TASK_DISPATCH §6）：全可空——label 备注 / account 预绑定 /
 * expires_hours 缺省 24h。整个消息 data 就是它（没有路径参数）。
 */
public record RegCodeIssueRequest(String label, String account, Integer expiresHours) {
}
