package com.example.npuchat

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message as ModelMessage
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.tool
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 看模型选工具准不准。只记录它想调用什么，返回假的结果，不会真的执行。
 * 工具、指令和说明都从 files/agent_trial.json 读，结果写到 files/agent_result.json，由电脑上的 agent/score.py 评分。
 */
@OptIn(ExperimentalApi::class)
class AgentTrial(private val context: Context, private val report: (String) -> Unit) {
    private class Described(private val description: String) : OpenApiTool {
        override fun getToolDescriptionJsonString() = description
        override fun execute(paramsJsonString: String) = error("不应该自动执行")
    }

    fun run() {
        val trial = JSONObject(File(context.filesDir, "agent_trial.json").readText())
        val output = File(context.filesDir, "agent_result.json")
        val results = JSONArray()
        val model = ModelStore.list(context).first { trial.getString("model") in it.fileName }
        val backend = when {
            ModelStore.chipOf(model.fileName) != null -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
            trial.optString("backend") == "GPU" -> Backend.GPU()
            else -> Backend.CPU(threadCount = 6)
        }
        ExperimentalFlags.enableNeonForNpuGreedySampling = true
        val engine = Engine(EngineConfig(model.file.path, backend, null, null, maxNumTokens = 4096, cacheDir = context.cacheDir.path))
        engine.use {
            engine.initialize()
            val runs = trial.getJSONArray("runs")
            for (index in 0 until runs.length()) {
                results.put(run(engine, runs.getJSONObject(index), trial))
                output.writeText(results.toString())
            }
        }
    }

    private fun run(engine: Engine, run: JSONObject, trial: JSONObject): JSONObject {
        ExperimentalFlags.enableConversationConstrainedDecoding = run.optBoolean("constrained")
        val tools = run.getJSONArray("tools").let { all -> (0 until all.length()).map { tool(Described(all.getJSONObject(it).toString())) } }
        val config = ConversationConfig(
            systemInstruction = Contents.of(run.getString("system")),
            tools = tools,
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 1.0),
            automaticToolCalling = false,
            prefillPrefaceOnInit = true,
        )
        val cases = trial.getJSONArray("cases")
        val answers = JSONArray()
        val start = SystemClock.elapsedRealtime()
        engine.createConversation(config).use { base ->
            val prefillMs = SystemClock.elapsedRealtime() - start
            report("  ${run.getString("name")}：读工具说明 $prefillMs 毫秒，${base.getTokenCount()} token")
            for (index in 0 until cases.length()) {
                val question = cases.getJSONObject(index).getString("q")
                answers.put(base.clone().use { ask(it, question, trial.getJSONObject("results")) })
            }
        }
        report("  ${run.getString("name")}：${cases.length()} 句，共 ${(SystemClock.elapsedRealtime() - start) / 1000} 秒")
        return JSONObject().put("name", run.getString("name")).put("answers", answers)
    }

    private fun ask(chat: Conversation, question: String, results: JSONObject): JSONObject {
        val calls = JSONArray()
        val answer = JSONObject().put("q", question).put("calls", calls)
        val start = SystemClock.elapsedRealtime()
        try {
            var reply = chat.sendMessage(question)
            answer.put("firstMs", SystemClock.elapsedRealtime() - start)
            var steps = 0
            while (reply.toolCalls.isNotEmpty() && steps++ < MAX_STEPS) {
                val responses = reply.toolCalls.map { call ->
                    calls.put(JSONObject().put("tool", call.name).put("args", JSONObject(call.arguments)).put("step", steps))
                    Content.ToolResponse(call.name, results.optString(call.name, "没有这个工具"))
                }
                reply = chat.sendMessage(ModelMessage.tool(Contents.of(responses)))
            }
            answer.put("text", reply.contents.toString()).put("steps", steps)
        } catch (e: Exception) {
            answer.put("error", e.toString().take(300))
        }
        return answer.put("ms", SystemClock.elapsedRealtime() - start)
    }

    private companion object {
        const val MAX_STEPS = 4
    }
}
