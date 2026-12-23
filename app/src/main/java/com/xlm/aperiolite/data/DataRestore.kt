package com.xlm.aperiolite.data

/** 恢复时解析出的一类账号（密钥仍是加密串）。 */
internal data class ParsedAccount(val id: String, val server: String, val secretEnc: String)

/**
 * 恢复结果：成功与否 + 哪些密钥本机解不开、必须重填。
 * 备份里的密钥是原机 Keystore（系统保险柜）加密串，换机
 * 必然解不开；以前恢复只报「已一键恢复，密钥如失效请重填」，
 * 用户不知道哪几份失效、界面还把坏密文当已填密钥。恢复
 * 成功但有待重填项时必须逐项列出，不假成功。
 */
data class RestoreOutcome(
    val ok: Boolean,
    val needsRefill: List<String> = emptyList()
) {
    /** 给用户看的恢复结果话：待重填逐项列清并指路去哪填。 */
    fun message(): String = when {
        !ok -> "备份包校验失败，未覆盖本地数据"
        needsRefill.isEmpty() -> "已一键恢复，密钥在本机都能解开，不用重填"
        else -> "已恢复，但有 " + needsRefill.size +
            " 项密钥在本机解不开（换机恢复的加密串只能在原机解），" +
            "需要重新填写：" + needsRefill.joinToString("；") +
            "。去设置→模型配置/账号里逐项重填，填好前这些配置不能用"
    }
}

/** 一份密钥恢复后存什么、要不要重填（纯逻辑，可单测）。 */
internal data class SecretRestorePlan(
    val storedEnc: String, val needsRefill: Boolean)

/**
 * 密钥恢复决策：备份里没带密钥→不存、不算待重填（本来就
 * 没填）；带了且本机能解→原样存；带了但解不开→本机同项
 * 有可用密钥就保留本机的（重恢复不冲掉已重填的），没有
 * 就清掉坏密文并标待重填，绝不把解不开的密文存回去冒充
 * 已填。
 */
internal fun planSecretRestore(
    importedEnc: String, importedUsable: Boolean,
    localUsableEnc: String?
): SecretRestorePlan = when {
    importedEnc.isEmpty() -> SecretRestorePlan("", false)
    importedUsable -> SecretRestorePlan(importedEnc, false)
    !localUsableEnc.isNullOrEmpty() ->
        SecretRestorePlan(localUsableEnc, false)
    else -> SecretRestorePlan("", true)
}
