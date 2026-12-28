package com.example.npuchat

import android.content.Context

/** 离线版没有云端模型，也没有联网的代码。 */
object Cloud {
    val models = emptyList<CloudModel>()

    fun hasKey(context: Context) = false

    fun saveKey(context: Context, key: String) = Unit

    fun address(context: Context) = ""

    fun saveAddress(context: Context, text: String) = false

    fun usedTokens(context: Context, id: String) = 0L

    fun send(
        context: Context, model: Model, summary: String, history: List<ChatEngine.Turn>, question: ChatEngine.Question,
        onText: (String) -> Unit, onEnd: (ChatEngine.End) -> Unit,
    ): Generation = error("离线版不能使用云端模型")
}
