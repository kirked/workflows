// Drives the official Java external task client; see README.md.
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.camunda.bpm.client.ExternalTaskClient;
import org.camunda.bpm.client.ExternalTaskClientBuilder;
import org.camunda.bpm.client.backoff.ErrorAwareBackoffStrategy;
import org.camunda.bpm.client.exception.ExternalTaskClientException;
import org.camunda.bpm.client.exception.NotFoundException;
import org.camunda.bpm.client.interceptor.auth.BasicAuthProvider;
import org.camunda.bpm.client.task.ExternalTask;
import org.camunda.bpm.client.task.ExternalTaskService;
import org.camunda.bpm.client.topic.TopicSubscriptionBuilder;
import org.camunda.bpm.client.variable.ClientValues;
import org.camunda.bpm.engine.variable.Variables;
import org.camunda.bpm.engine.variable.value.FileValue;
import org.camunda.bpm.engine.variable.value.TypedValue;

public class Driver {
  static final String BASE = System.getenv().getOrDefault("BASE_URL", "http://127.0.0.1:18090/engine-rest");
  static final String USER = System.getenv().getOrDefault("WF_USER", "admin");
  static final String PASSWORD = System.getenv("WF_PASSWORD");
  static final String KEY = "java-" + System.currentTimeMillis();
  static final ObjectMapper JSON = new ObjectMapper();
  static final HttpClient HTTP = HttpClient.newHttpClient();
  static final AtomicInteger FETCHES = new AtomicInteger();
  static final String DATE = "2024-03-05T10:20:30.123+0000";
  // not valid UTF-8, so that any text handling shows
  static final byte[] BLOB = {0, 1, 2, 13, 10, 127, -128, -2, -1};
  static int failures;

  // `at` is taken in the handler: client.stop() waits out the pending long poll
  record Got(ExternalTask task, ExternalTaskService service, long at) {}
  interface Step { void run() throws Exception; }

  static void check(String name, Step step) {
    try {
      step.run();
      System.out.println("PASS " + name);
    } catch (Throwable e) {
      failures++;
      System.out.println("FAIL " + name + ": " + e);
    }
  }

  static void expect(boolean ok, Object detail) {
    if (!ok) throw new AssertionError(String.valueOf(detail));
  }

  static void eq(Object want, Object got) {
    expect(Objects.deepEquals(want, got), "want " + want + " got " + got);
  }

  static JsonNode rest(String method, String path, Object body) throws Exception {
    var auth = Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    var req = HttpRequest.newBuilder(URI.create(BASE + path))
        .header("Authorization", "Basic " + auth)
        .header("Content-Type", "application/json")
        .method(method, body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
        .build();
    var res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
    expect(res.statusCode() < 300, method + " " + path + " " + res.statusCode() + " " + res.body());
    return res.body().isEmpty() ? null : JSON.readTree(res.body());
  }

  static ExternalTaskClientBuilder builder(long wait, String user) {
    return ExternalTaskClient.create()
        .baseUrl(BASE)
        .workerId("java-worker")
        .addInterceptor(new BasicAuthProvider(user, PASSWORD))
        .addInterceptor(ctx -> FETCHES.incrementAndGet())
        .asyncResponseTimeout(wait)
        .lockDuration(20000)
        .orderByCreateTime()
        .desc();
  }

  static List<Got> fetch(int want, long timeout, List<String> topics,
                         java.util.function.Consumer<TopicSubscriptionBuilder> config,
                         Step whileWaiting) throws Exception {
    var queue = new LinkedBlockingQueue<Got>();
    var client = builder(3000, USER).disableBackoffStrategy().disableAutoFetching().build();
    for (var topic : topics) {
      var sub = client.subscribe(topic).businessKey(KEY).handler((t, s) -> queue.add(new Got(t, s, System.currentTimeMillis())));
      if (config != null) config.accept(sub);
      sub.open();
    }
    client.start();
    var out = new ArrayList<Got>();
    try {
      if (whileWaiting != null) whileWaiting.run();
      var end = System.currentTimeMillis() + timeout;
      while (out.size() < want) {
        var got = queue.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        if (got == null) break;
        out.add(got);
      }
    } finally {
      client.stop();
    }
    return out;
  }

  static Got one(String topic) throws Exception {
    var got = fetch(1, 8000, List.of(topic), null, null);
    expect(got.size() == 1, "no task for " + topic);
    return got.get(0);
  }

  static Map<String, Object> typed(String type, Object value) {
    var m = new HashMap<String, Object>();
    m.put("type", type);
    m.put("value", value);
    return m;
  }

  static Map<String, Object> startVariables() {
    var v = new LinkedHashMap<String, Object>();
    v.put("string", typed("String", "héllo"));
    v.put("int", typed("Integer", 42));
    v.put("long", typed("Long", 5000000000L));
    v.put("short", typed("Short", 7));
    v.put("double", typed("Double", 2.0));
    v.put("bool", typed("Boolean", true));
    v.put("date", typed("Date", DATE));
    v.put("nil", typed("Null", null));
    v.put("bytes", typed("Bytes", "AAEC/w=="));
    var file = typed("File", Base64.getEncoder().encodeToString(BLOB));
    file.put("valueInfo", Map.of("filename", "start.bin", "mimeType", "application/x-test"));
    v.put("file", file);
    v.put("json", typed("Json", "{\"a\":[1,2]}"));
    v.put("xml", typed("Xml", "<a><b>1</b></a>"));
    var list = typed("Object", "[\"x\",\"y\"]");
    list.put("valueInfo", Map.of("serializationDataFormat", "application/json",
                                 "objectTypeName", "java.util.ArrayList"));
    v.put("list", list);
    return v;
  }

  static long millis(JsonNode date) throws Exception {
    return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ").parse(date.asText()).getTime();
  }

  static void checkFile(ExternalTask t, String name, String filename, String mime, byte[] content)
      throws Exception {
    FileValue file = t.getVariableTyped(name);
    eq(filename, file.getFilename());
    eq(mime, file.getMimeType());
    try (var in = file.getValue()) {
      eq(content, in.readAllBytes());
    }
  }

  static JsonNode view(String id) throws Exception {
    return rest("GET", "/external-task/" + id, null);
  }

  static void checkVariables(ExternalTask t) throws Exception {
    eq("héllo", t.getVariable("string"));
    eq(42, t.getVariable("int"));
    eq(5000000000L, t.getVariable("long"));
    eq((short) 7, t.getVariable("short"));
    eq(2.0, t.getVariable("double"));
    eq(true, t.getVariable("bool"));
    eq(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ").parse(DATE), t.getVariable("date"));
    eq(null, t.getVariable("nil"));
    expect(t.getAllVariables().containsKey("nil"), "nil missing");
    eq(new byte[] {0, 1, 2, -1}, t.getVariable("bytes"));
    TypedValue json = t.getVariableTyped("json");
    eq("json", json.getType().getName());
    eq(JSON.readTree("{\"a\":[1,2]}"), JSON.readTree((String) json.getValue()));
    TypedValue xml = t.getVariableTyped("xml");
    eq("xml", xml.getType().getName());
    eq("<a><b>1</b></a>", xml.getValue());
    eq(List.of("x", "y"), t.getVariable("list"));
  }

  static Map<String, Object> outputs() throws Exception {
    var v = new HashMap<String, Object>();
    v.put("string", "out");
    v.put("int", -1);
    v.put("long", -5000000000L);
    v.put("short", (short) -7);
    v.put("double", 1.5);
    v.put("bool", false);
    v.put("date", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ").parse(DATE));
    v.put("nil", null);
    v.put("bytes", new byte[] {9, 8});
    v.put("json", ClientValues.jsonValue("{\"z\":null}"));
    v.put("xml", ClientValues.xmlValue("<z/>"));
    v.put("list", Variables.objectValue(List.of("q"))
        .serializationDataFormat("application/json").create());
    v.put("map", Map.of("k", 1));
    v.put("out", Variables.fileValue("out.txt").file("héllo".getBytes(StandardCharsets.UTF_8))
        .mimeType("text/plain").encoding(StandardCharsets.UTF_8).create());
    return v;
  }

  public static void main(String[] args) throws Exception {
    var pid = new String[1];
    var tasks = new HashMap<String, Got>();

    check("basic-auth-refused", () -> {
      var errors = new LinkedBlockingQueue<ExternalTaskClientException>();
      var client = builder(1000, "nobody") // wrong passwords would lock admin out
          .backoffStrategy(new ErrorAwareBackoffStrategy() {
            public void reconfigure(List<ExternalTask> ts, ExternalTaskClientException e) {
              if (e != null) errors.add(e);
            }
            public long calculateBackoffTime() { return 500; }
          })
          .build();
      client.subscribe("ec-a").handler((t, s) -> {}).open();
      var e = errors.poll(5, TimeUnit.SECONDS);
      client.stop();
      // a 401 has no body, which the client reports as a lost connection
      expect(e != null, "no error");
    });

    check("long-poll-multiple-topics", () -> {
      var sent = new long[2];
      long before = FETCHES.get();
      var got = fetch(2, 10000, List.of("ec-a", "ec-b"), null, () -> {
        Thread.sleep(1500);
        sent[0] = FETCHES.get();
        pid[0] = rest("POST", "/process-definition/key/ec-clients/start",
            Map.of("businessKey", KEY, "variables", startVariables())).get("id").asText();
        sent[1] = System.currentTimeMillis();
      });
      var latency = Math.max(got.stream().mapToLong(Got::at).max().orElse(0) - sent[1], 0);
      eq(2, got.size());
      // one request was waiting when the instance started
      eq(1L, sent[0] - before);
      for (var g : got) tasks.put(g.task().getTopicName(), g);
      eq(Set.of("ec-a", "ec-b"), tasks.keySet());
      expect(latency < 1500, "latency " + latency);
    });

    check("fetched-fields", () -> {
      var t = tasks.get("ec-a").task();
      eq(pid[0], t.getProcessInstanceId());
      eq("a", t.getActivityId());
      eq(KEY, t.getBusinessKey());
      eq("ec-clients", t.getProcessDefinitionKey());
      eq("v1", t.getProcessDefinitionVersionTag());
      eq("java-worker", t.getWorkerId());
      eq(7L, t.getPriority());
      eq(null, t.getRetries());
      expect(t.getCreateTime() != null && t.getLockExpirationTime().after(new Date()), "times");
      expect(t.getActivityInstanceId() != null && t.getExecutionId() != null, "ids");
    });

    check("variables-read", () -> checkVariables(tasks.get("ec-a").task()));

    // the task is in a branch, so the client reads through an execution id
    check("file-read", () ->
        checkFile(tasks.get("ec-a").task(), "file", "start.bin", "application/x-test", BLOB));

    check("extendLock", () -> {
      var a = tasks.get("ec-a");
      var before = millis(view(a.task().getId()).get("lockExpirationTime"));
      a.service().extendLock(a.task(), 90000);
      var after = millis(view(a.task().getId()).get("lockExpirationTime"));
      expect(after - before > 50000, after - before);
    });

    check("unlock-and-lock", () -> {
      var b = tasks.get("ec-b");
      b.service().unlock(b.task());
      expect(view(b.task().getId()).get("workerId").isNull(), "still locked");
      b.service().lock(b.task(), 30000);
      eq("java-worker", view(b.task().getId()).get("workerId").asText());
      b.service().unlock(b.task());
      var again = one("ec-b");
      eq(b.task().getId(), again.task().getId());
      tasks.put("ec-b", again);
    });

    check("handleFailure-retries", () -> {
      var b = tasks.get("ec-b");
      var start = System.currentTimeMillis();
      b.service().handleFailure(b.task(), "broke", "stack\ntrace", 2, 2000);
      var again = one("ec-b");
      var waited = again.at() - start;
      expect(waited > 1800 && waited < 5000, "waited " + waited);
      eq(2, again.task().getRetries());
      eq("broke", again.task().getErrorMessage());
      eq("stack\ntrace", again.task().getErrorDetails());
      again.service().handleFailure(again.task(), "dead", "d", 0, 0);
      expect(fetch(1, 1500, List.of("ec-b"), null, null).isEmpty(), "fetched with no retries");
      eq(1, rest("GET", "/incident?processInstanceId=" + pid[0], null).size());
      rest("PUT", "/external-task/" + b.task().getId() + "/retries", Map.of("retries", 1));
      tasks.put("ec-b", one("ec-b"));
      eq(0, rest("GET", "/incident?processInstanceId=" + pid[0], null).size());
    });

    check("topic-options", () -> {
      var a = tasks.get("ec-a");
      a.service().unlock(a.task());
      var got = fetch(1, 5000, List.of("ec-a"), s -> s.variables("int", "string")
          .includeExtensionProperties(true)
          .processDefinitionKey("ec-clients")
          .processDefinitionVersionTag("v1")
          .processVariableEquals("int", 42)
          .withoutTenantId(), null);
      eq(1, got.size());
      eq(Set.of("int", "string"), got.get(0).task().getAllVariables().keySet());
      eq("blue", got.get(0).task().getExtensionProperty("colour"));
      tasks.put("ec-a", got.get(0));
    });

    check("setVariables", () -> {
      var b = tasks.get("ec-b");
      b.service().setVariables(b.task(), Map.of("extra", "set"));
      eq("set", rest("GET", "/process-instance/" + pid[0] + "/variables/extra", null).get("value").asText());
    });

    check("complete-variables", () -> {
      var a = tasks.get("ec-a");
      a.service().complete(a.task(), outputs());
      var vs = rest("GET", "/process-instance/" + pid[0] + "/variables?deserializeValues=false", null);
      var types = Map.ofEntries(Map.entry("string", "String"), Map.entry("int", "Integer"),
          Map.entry("long", "Long"), Map.entry("short", "Short"), Map.entry("double", "Double"),
          Map.entry("bool", "Boolean"), Map.entry("date", "Date"), Map.entry("nil", "Null"),
          Map.entry("bytes", "Bytes"), Map.entry("json", "Json"), Map.entry("xml", "Xml"),
          Map.entry("list", "Object"), Map.entry("map", "Object"),
          Map.entry("file", "File"), Map.entry("out", "File"));
      for (var e : types.entrySet()) eq(e.getValue(), vs.get(e.getKey()).get("type").asText());
      var b = tasks.get("ec-b");
      b.service().complete(b.task(), null, Map.of("localOnly", "l"));
      var c = one("ec-c");
      tasks.put("ec-c", c);
      var t = c.task();
      eq("out", t.getVariable("string"));
      eq(-5000000000L, t.getVariable("long"));
      eq((short) -7, t.getVariable("short"));
      eq(new byte[] {9, 8}, t.getVariable("bytes"));
      eq(List.of("q"), t.getVariable("list"));
      eq(Map.of("k", 1), t.getVariable("map"));
      checkFile(t, "out", "out.txt", "text/plain", "héllo".getBytes(StandardCharsets.UTF_8));
      checkFile(t, "file", "start.bin", "application/x-test", BLOB);
      eq(null, t.getVariable("localOnly"));
    });

    check("handleBpmnError", () -> {
      var c = tasks.get("ec-c");
      var copy = Variables.fileValue("copy.bin").file(BLOB).create();
      c.service().handleBpmnError(c.task(), "NOPE", "boom", Map.of("why", "because", "copy", copy));
      var d = one("ec-d");
      tasks.put("ec-d", d);
      eq("NOPE", d.task().getVariable("code"));
      eq("boom", d.task().getVariable("msg"));
      eq("because", d.task().getVariable("why"));
      FileValue copied = d.task().getVariableTyped("copy");
      try (var in = copied.getValue()) {
        eq(BLOB, in.readAllBytes());
      }
    });

    // last, so that a refusal leaves the task for the next check
    check("complete-file-variable", () -> {
      var d = tasks.get("ec-d");
      var file = Variables.fileValue("f.txt").file("hi".getBytes()).mimeType("text/plain").create();
      d.service().complete(d.task(), Map.of("file", file));
    });

    check("complete-ends-instance", () -> {
      var d = tasks.get("ec-d");
      if (rest("GET", "/external-task/count?topicName=ec-d&processInstanceId=" + pid[0], null)
          .get("count").asInt() > 0) {
        d.service().complete(d.task());
      }
      eq(0, rest("GET", "/process-instance?processInstanceIds=" + pid[0], null).size());
    });

    check("unknown-task-error", () -> {
      var d = tasks.get("ec-d");
      try {
        d.service().complete(d.task());
        expect(false, "no error");
      } catch (NotFoundException e) {
        expect(e.getMessage().contains("does not exist"), e.getMessage());
      }
    });

    System.out.println(failures + " failed");
    System.exit(failures == 0 ? 0 : 1);
  }
}
