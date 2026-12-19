import static datadog.trace.agent.test.utils.TraceUtils.runUnderTrace
import static datadog.trace.agent.test.utils.TraceUtils.runnableUnderTrace

import com.openai.core.http.AsyncStreamResponse
import com.openai.core.http.HttpResponseFor
import com.openai.core.http.StreamResponse
import com.openai.models.chat.completions.ChatCompletion
import com.openai.models.chat.completions.ChatCompletionChunk
import datadog.trace.api.DDSpanTypes
import datadog.trace.api.llmobs.LLMObs
import datadog.trace.bootstrap.instrumentation.api.Tags
import datadog.trace.instrumentation.openai_java.CommonTags
import java.util.concurrent.CompletableFuture
import java.util.stream.Stream

class ChatCompletionServiceTest extends OpenAiTest {

  def "create chat/completion test"() {
    ChatCompletion resp = runUnderTrace("parent") {
      openAiClient.chat().completions().create(params)
    }

    expect:
    resp != null
    and:
    assertChatCompletionTrace(false)

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create chat/completion test withRawResponse"() {
    HttpResponseFor<ChatCompletion> resp = runUnderTrace("parent") {
      openAiClient.chat().withRawResponse().completions().create(params)
    }

    expect:
    resp.statusCode() == 200
    resp.parse().valid // force response parsing, so it sets all the tags
    and:
    assertChatCompletionTrace(false)

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create streaming chat/completion test"() {
    runnableUnderTrace("parent") {
      StreamResponse<ChatCompletionChunk> streamCompletion = openAiClient.chat().completions().createStreaming(params)
      try (Stream stream = streamCompletion.stream()) {
        stream.forEach {
          // consume the stream
        }
      }
    }

    expect:
    assertChatCompletionTrace(true, null, [stream: true])

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create streaming chat/completion test withRawResponse"() {
    runnableUnderTrace("parent") {
      HttpResponseFor<StreamResponse<ChatCompletionChunk>> streamCompletion = openAiClient.chat().completions().withRawResponse().createStreaming(params)
      try (Stream stream = streamCompletion.parse().stream()) {
        stream.forEach {
          // consume the stream
        }
      }
    }

    expect:
    assertChatCompletionTrace(true, null, [stream: true])

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create async chat/completion test"() {
    CompletableFuture<ChatCompletion> completionFuture = runUnderTrace("parent") {
      openAiClient.async().chat().completions().create(params)
    }

    completionFuture.get()

    expect:
    assertChatCompletionTrace(false)

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create async chat/completion test withRawResponse"() {
    CompletableFuture<HttpResponseFor<ChatCompletion>> completionFuture = runUnderTrace("parent") {
      openAiClient.async().chat().completions().withRawResponse().create(params)
    }

    def resp = completionFuture.get()
    resp.parse().valid // force response parsing, so it sets all the tags

    expect:
    assertChatCompletionTrace(false)

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create streaming async chat/completion test"() {
    AsyncStreamResponse<ChatCompletionChunk> asyncResp = runUnderTrace("parent") {
      openAiClient.async().chat().completions().createStreaming(params)
    }
    asyncResp.subscribe {
      // consume completions
    }
    asyncResp.onCompleteFuture().get()
    expect:
    assertChatCompletionTrace(true, null, [stream: true])

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create streaming async chat/completion test withRawResponse"() {
    CompletableFuture<HttpResponseFor<StreamResponse<ChatCompletionChunk>>> future = runUnderTrace("parent") {
      openAiClient.async().chat().completions().withRawResponse().createStreaming(params)
    }
    HttpResponseFor<StreamResponse<ChatCompletionChunk>> resp = future.get()
    try (Stream stream = resp.parse().stream()) {
      stream.forEach {
        // consume the stream
      }
    }
    expect:
    resp.statusCode() == 200
    assertChatCompletionTrace(true, null, [stream: true])

    where:
    params << [chatCompletionCreateParams(false), chatCompletionCreateParams(true)]
  }

  def "create chat/completion test with tool calls"() {
    runUnderTrace("parent") {
      openAiClient.chat().completions().create(chatCompletionCreateParamsWithTools())
    }

    expect:
    List<LLMObs.LLMMessage> outputTag = []
    List<Map<String, Object>> toolDefinitions = []
    assertChatCompletionTrace(false, outputTag, [:], true, toolDefinitions)
    and:
    toolDefinitions.size() == 1
    toolDefinitions[0].name == "extract_student_info"
    toolDefinitions[0].description == "Get the student information from the body of the input text"
    toolDefinitions[0].schema.type == "object"
    (toolDefinitions[0].schema.properties as Map).containsKey("name")
    (toolDefinitions[0].schema.properties as Map).containsKey("major")
    (toolDefinitions[0].schema.properties as Map).containsKey("school")
    (toolDefinitions[0].schema.properties as Map).containsKey("grades")
    (toolDefinitions[0].schema.properties as Map).containsKey("clubs")
    and:
    outputTag.size() == 1
    LLMObs.LLMMessage outputMsg = outputTag.get(0)
    outputMsg.toolCalls.size() == 1
    def toolcall = outputMsg.toolCalls.get(0)
    toolcall.name == "extract_student_info"
    toolcall.toolId instanceof String
    toolcall.type == "function"
    toolcall.arguments == [
      name: 'David Nguyen',
      major: 'computer science',
      school: 'Stanford University',
      grades: 3.8,
      clubs: ['Chess Club', 'South Asian Student Association']
    ]
  }

  def "create chat/completion test with raw tool definition"() {
    runUnderTrace("parent") {
      openAiClient.chat().completions().create(chatCompletionCreateParamsWithRawTools())
    }

    expect:
    List<Map<String, Object>> toolDefinitions = []
    assertChatCompletionTrace(false, null, [:], true, toolDefinitions)
    and:
    toolDefinitions.size() == 1
    toolDefinitions[0].name == "extract_student_info_raw"
    toolDefinitions[0].description == "Extract student information from the input text"
    toolDefinitions[0].schema.type == "object"
    (toolDefinitions[0].schema.properties as Map).containsKey("name")
    (toolDefinitions[0].schema.properties as Map).containsKey("major")
    toolDefinitions[0].schema.required == ["name"]
  }

  def "create chat/completion test with tool choice"() {
    runUnderTrace("parent") {
      openAiClient.chat().completions().create(chatCompletionCreateParamsWithToolChoice())
    }

    expect:
    List<LLMObs.LLMMessage> outputTag = []
    List<Map<String, Object>> toolDefinitions = []
    assertChatCompletionTrace(false, outputTag, [tool_choice: "function"], true, toolDefinitions)
    and:
    toolDefinitions.size() == 1
    toolDefinitions[0].name == "extract_student_info"
    toolDefinitions[0].description == "Get the student information from the body of the input text"
    and:
    outputTag.size() == 1
    LLMObs.LLMMessage outputMsg = outputTag.get(0)
    outputMsg.toolCalls.size() == 1
    def toolcall = outputMsg.toolCalls.get(0)
    toolcall.name == "extract_student_info"
    toolcall.toolId instanceof String
    toolcall.type == "function"
    toolcall.arguments == [
      name: 'David Nguyen',
      major: 'computer science',
      school: 'Stanford University',
      grades: 3.8,
      clubs: ['Chess Club', 'South Asian Student Association']
    ]
  }

  def "create streaming chat/completion test with tool calls"() {
    runnableUnderTrace("parent") {
      StreamResponse<ChatCompletionChunk> streamCompletion = openAiClient.chat().completions().createStreaming(chatCompletionCreateParamsWithTools())
      try (Stream stream = streamCompletion.stream()) {
        stream.forEach {
          chunk ->
          // chunks.add(chunk)
        }
      }
    }

    expect:
    List<LLMObs.LLMMessage> outputTag = []
    List<Map<String, Object>> toolDefinitions = []
    assertChatCompletionTrace(true, outputTag, [stream: true], true, toolDefinitions)
    and:
    toolDefinitions.size() == 1
    toolDefinitions[0].name == "extract_student_info"
    toolDefinitions[0].description == "Get the student information from the body of the input text"
    and:
    outputTag.size() == 1
    LLMObs.LLMMessage outputMsg = outputTag.get(0)
    outputMsg.toolCalls.size() == 1
    def toolcall = outputMsg.toolCalls.get(0)
    toolcall.name == "extract_student_info"
    toolcall.toolId instanceof String
    toolcall.type == "function"
    toolcall.arguments == [
      name: 'David Nguyen',
      major: 'computer science',
      school: 'Stanford University',
      grades: 3.8,
      clubs: ['Chess Club', 'South Asian Student Association']
    ]
  }

  def "create chat/completion test with multi-choice response"() {
    ChatCompletion resp = runUnderTrace("parent") {
      openAiClient.chat().completions().create(params)
    }

    expect:
    resp != null
    resp._choices().asKnown().get().size() == 3
    and:
    List<LLMObs.LLMMessage> outputTag = []
    assertChatCompletionTrace(false, outputTag, [n:3])
    and:
    outputTag.size() == 3
    outputTag.each { msg ->
      assert msg.role == "assistant"
      assert msg.content == "Hello, world!"
    }

    where:
    params << [chatCompletionCreateParamsMultiChoice(false), chatCompletionCreateParamsMultiChoice(true)]
  }

  def "create chat/completion test with multi-choice response withRawResponse"() {
    HttpResponseFor<ChatCompletion> resp = runUnderTrace("parent") {
      openAiClient.chat().withRawResponse().completions().create(params)
    }

    expect:
    resp.statusCode() == 200
    resp.parse()._choices().asKnown().get().size() == 3
    and:
    List<LLMObs.LLMMessage> outputTag = []
    assertChatCompletionTrace(false, outputTag, [n:3])
    and:
    outputTag.size() == 3
    outputTag.each { msg ->
      assert msg.role == "assistant"
      assert msg.content == "Hello, world!"
    }

    where:
    params << [chatCompletionCreateParamsMultiChoice(false), chatCompletionCreateParamsMultiChoice(true)]
  }

  def "create streaming chat/completion test with multi-choice response"() {
    runnableUnderTrace("parent") {
      StreamResponse<ChatCompletionChunk> streamCompletion = openAiClient.chat().completions().createStreaming(params)
      try (Stream stream = streamCompletion.stream()) {
        stream.forEach {
          // consume the stream
        }
      }
    }

    expect:
    List<LLMObs.LLMMessage> outputTag = []
    assertChatCompletionTrace(true, outputTag, [stream:true, n:3])
    and:
    outputTag.size() == 3
    outputTag.each {
      msg ->
      assert msg.role == "assistant"
      assert msg.content == "Hello, world!"
    }

    where:
    params << [chatCompletionCreateParamsMultiChoice(false), chatCompletionCreateParamsMultiChoice(true)]
  }

  def "create async chat/completion test with multi-choice response"() {
    CompletableFuture<ChatCompletion> completionFuture = runUnderTrace("parent") {
      openAiClient.async().chat().completions().create(params)
    }

    ChatCompletion resp = completionFuture.get()

    expect:
    resp != null
    resp._choices().asKnown().get().size() == 3
    and:
    List<LLMObs.LLMMessage> outputTag = []
    assertChatCompletionTrace(false, outputTag, [n:3])
    and:
    outputTag.size() == 3
    outputTag.each { msg ->
      assert msg.role == "assistant"
      assert msg.content == "Hello, world!"
    }

    where:
    params << [chatCompletionCreateParamsMultiChoice(false), chatCompletionCreateParamsMultiChoice(true)]
  }

  private void assertChatCompletionTrace(boolean isStreaming) {
    assertChatCompletionTrace(isStreaming, null, [:])
  }

  private void assertChatCompletionTrace(boolean isStreaming, List outputTagsOut, Map metadata) {
    assertChatCompletionTrace(isStreaming, outputTagsOut, metadata, false, null)
  }

  private void assertChatCompletionTrace(boolean isStreaming, List outputTagsOut, Map metadata, boolean expectToolDefinitions, List<Map<String, Object>> toolDefinitionsOut) {
    def expectedMetadata = new LinkedHashMap(metadata)
    expectedMetadata.putIfAbsent("stream", isStreaming)

    assertTraces(1) {
      trace(3) {
        sortSpansByStart()
        span(0) {
          operationName "parent"
          parent()
          errored false
        }
        span(1) {
          operationName "openai.request"
          resourceName "createChatCompletion"
          childOf span(0)
          errored false
          spanType DDSpanTypes.LLMOBS
          tags {
            "_ml_obs_tag.span.kind" "llm"
            "_ml_obs_tag.model_provider" "openai"
            "_ml_obs_tag.model_name" String
            "_ml_obs_tag.metadata" expectedMetadata
            "_ml_obs_tag.input" List
            "_ml_obs_tag.output" List
            def outputTags = tag("_ml_obs_tag.output")
            if (outputTagsOut != null && outputTags != null) {
              outputTagsOut.addAll(outputTags)
            }
            if (!isStreaming) {
              // streamed completions missing usage data
              "_ml_obs_metric.input_tokens" Long
              "_ml_obs_metric.output_tokens" Long
              "_ml_obs_metric.total_tokens" Long
              "_ml_obs_metric.cache_read_input_tokens" Long
            }
            "_ml_obs_tag.parent_id" "undefined"
            "_ml_obs_tag.sampling_decision" "1"
            "_ml_obs_tag.sample_rate" "1"
            "_ml_obs_tag.ml_app" String
            "gen_ai.operation.name" "llm"
            "gen_ai.request.model" String
            "gen_ai.provider.name" "openai"
            "gen_ai.application.name" String
            if (!isStreaming) {
              // streamed completions missing usage data
              "gen_ai.usage.input_tokens" Double
              "gen_ai.usage.output_tokens" Double
              "gen_ai.usage.total_tokens" Double
              "gen_ai.usage.cache_read_input_tokens" Double
            }
            "_dd.llmobs.artificial_gen_ai_tags" "true"
            "_ml_obs_tag.service" String
            "$CommonTags.DDTRACE_VERSION" String
            if (expectToolDefinitions) {
              "$CommonTags.TOOL_DEFINITIONS" List
              def toolDefinitions = tag("$CommonTags.TOOL_DEFINITIONS")
              if (toolDefinitionsOut != null && toolDefinitions != null) {
                toolDefinitionsOut.addAll(toolDefinitions)
              }
            }
            "$CommonTags.SOURCE" "integration"
            "$CommonTags.INTEGRATION" "openai"
            "$CommonTags.ERROR" 0
            "openai.request.method" "POST"
            "openai.request.endpoint" "/v1/chat/completions"
            "openai.api_base" openAiBaseApi
            "openai.organization.ratelimit.requests.limit" 30000
            "openai.organization.ratelimit.requests.remaining" Integer
            "openai.organization.ratelimit.tokens.limit" 150000000
            "openai.organization.ratelimit.tokens.remaining" Integer
            "$CommonTags.OPENAI_REQUEST_MODEL" "gpt-4o-mini"
            "$CommonTags.OPENAI_RESPONSE_MODEL" "gpt-4o-mini-2024-07-18"
            "$CommonTags.OPENAI_ORGANIZATION" "datadog-staging"
            "$Tags.COMPONENT" "openai"
            "$Tags.SPAN_KIND" Tags.SPAN_KIND_CLIENT
            defaultTags()
          }
        }
        span(2) {
          operationName "okhttp.request"
          resourceName "POST /v1/chat/completions"
          childOf span(1)
          errored false
          spanType "http"
        }
      }
    }
  }
}
