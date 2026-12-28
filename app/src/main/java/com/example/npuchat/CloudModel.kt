package com.example.npuchat

/** 云端模型。只有联网版的 Cloud 会列出来，离线版的列表是空的，也没有联网权限。 */
data class CloudModel(val id: String, val name: String) {
    companion object {
        /**
         * 这些模型能记住 100 万 token，但每次提问都要重发前面的对话，全都算进额度，
         * 所以到这个长度就压缩成摘要。第一个是默认值。
         */
        val CONTEXT_CHOICES = listOf(16384, 32768, 131072)
    }
}

/** 正在进行的一次生成。 */
interface Generation {
    fun cancel()
}
