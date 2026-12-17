// Drives the official JavaScript external task client; see README.md.
// usage: node driver.mjs <directory holding the installed node_modules>
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const entry = createRequire(join(resolve(process.argv[2]), "x.js"))
  .resolve("camunda-external-task-client-js");
const { Client, BasicAuthInterceptor, Variables, File } = await import(pathToFileURL(entry));

const BASE = process.env.BASE_URL ?? "http://127.0.0.1:18090/engine-rest";
const USER = process.env.WF_USER ?? "admin";
const PASSWORD = process.env.WF_PASSWORD;
const KEY = `js-${Date.now()}`;
const DATE = "2024-03-05T10:20:30.123+0000";
// not valid UTF-8, so that any text handling shows
const BLOB = Buffer.from([0, 1, 2, 13, 10, 127, 128, 254, 255]);
const LOCAL = new URL("ec.bpmn", import.meta.url).pathname;
let failures = 0;
let fetches = 0;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function check(name, step) {
  try {
    await step();
    console.log(`PASS ${name}`);
  } catch (e) {
    failures++;
    console.log(`FAIL ${name}: ${e.message}`);
  }
}

async function rest(method, path, body) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      authorization: "Basic " + Buffer.from(`${USER}:${PASSWORD}`).toString("base64"),
      "content-type": "application/json",
    },
    body: body && JSON.stringify(body),
  });
  const text = await res.text();
  assert.ok(res.ok, `${method} ${path} ${res.status} ${text}`);
  return text ? JSON.parse(text) : null;
}

function client(options, user = USER) {
  const c = new Client({
    baseUrl: BASE,
    workerId: "js-worker",
    interceptors: [
      new BasicAuthInterceptor({ username: user, password: PASSWORD }),
      (config) => (fetches++, config),
    ],
    asyncResponseTimeout: 3000,
    interval: 100,
    lockDuration: 20000,
    autoPoll: false,
    ...options,
  });
  c.on("poll:error", () => {});
  return c;
}

// resolves once `want` tasks arrive or `timeout` passes, then lets the pending poll drain
async function take(want, timeout, topics, options = {}, whileWaiting, clientOptions) {
  const c = client(clientOptions);
  const got = [];
  let done;
  const enough = new Promise((r) => (done = r));
  for (const topic of topics) {
    c.subscribe(topic, { businessKey: KEY, ...options }, ({ task, taskService }) => {
      got.push({ task, service: taskService, at: Date.now() });
      if (got.length === want) done();
    });
  }
  c.start();
  if (whileWaiting) await whileWaiting();
  await Promise.race([enough, sleep(timeout)]);
  const idle = new Promise((r) => (c.once("poll:success", r), c.once("poll:error", r)));
  c.stop();
  await Promise.race([idle, sleep(3500)]);
  return got;
}

async function one(topic) {
  const got = await take(1, 8000, [topic]);
  assert.equal(got.length, 1, `no task for ${topic}`);
  return got[0];
}

const startVariables = {
  string: { type: "String", value: "héllo" },
  int: { type: "Integer", value: 42 },
  long: { type: "Long", value: 5000000000 },
  short: { type: "Short", value: 7 },
  double: { type: "Double", value: 2.5 },
  bool: { type: "Boolean", value: true },
  date: { type: "Date", value: DATE },
  nil: { type: "Null", value: null },
  bytes: { type: "Bytes", value: "AAEC/w==" },
  file: {
    type: "File",
    value: BLOB.toString("base64"),
    valueInfo: { filename: "start.bin", mimeType: "application/x-test" },
  },
  json: { type: "Json", value: '{"a":[1,2]}' },
  xml: { type: "Xml", value: "<a><b>1</b></a>" },
  list: {
    type: "Object",
    value: '["x","y"]',
    valueInfo: { serializationDataFormat: "application/json", objectTypeName: "java.util.ArrayList" },
  },
};

const view = (id) => rest("GET", `/external-task/${id}`);
const incidents = (pid) => rest("GET", `/incident?processInstanceId=${pid}`);
const lockMillis = async (id) => Date.parse((await view(id)).lockExpirationTime);

let pid;
const tasks = {};

await check("basic-auth-refused", async () => {
  // an unknown user: wrong passwords would lock admin out
  const c = client({}, "nobody");
  const error = new Promise((r) => c.once("poll:error", r));
  c.subscribe("ec-a", () => {});
  c.start();
  const e = await Promise.race([error, sleep(5000)]);
  c.stop();
  assert.match(String(e?.message), /401/);
});

await check("long-poll-multiple-topics", async () => {
  let sent;
  let started;
  const before = fetches;
  const got = await take(2, 10000, ["ec-a", "ec-b"], {}, async () => {
    await sleep(1500);
    sent = fetches - before;
    pid = (await rest("POST", "/process-definition/key/ec-clients/start",
      { businessKey: KEY, variables: startVariables })).id;
    started = Date.now();
  });
  assert.equal(got.length, 2);
  for (const g of got) tasks[g.task.topicName] = g;
  assert.deepEqual(Object.keys(tasks).sort(), ["ec-a", "ec-b"]);
  assert.equal(sent, 1);
  const latency = Math.max(...got.map((g) => g.at)) - started;
  assert.ok(latency < 1500, `latency ${latency}`);
});

await check("fetched-fields", async () => {
  const t = tasks["ec-a"].task;
  assert.equal(t.processInstanceId, pid);
  assert.equal(t.activityId, "a");
  assert.equal(t.businessKey, KEY);
  assert.equal(t.processDefinitionKey, "ec-clients");
  assert.equal(t.workerId, "js-worker");
  assert.equal(t.priority, 7);
  assert.equal(t.retries, null);
  assert.ok(Date.parse(t.lockExpirationTime) > Date.now() && t.createTime && t.executionId);
});

await check("variables-read", async () => {
  const v = tasks["ec-a"].task.variables;
  assert.equal(v.get("string"), "héllo");
  assert.equal(v.get("int"), 42);
  assert.equal(v.get("long"), 5000000000);
  assert.equal(v.get("short"), 7);
  assert.equal(v.get("double"), 2.5);
  assert.equal(v.get("bool"), true);
  assert.equal(v.get("date").getTime(), Date.parse(DATE));
  assert.equal(v.get("nil"), null);
  assert.equal(v.get("bytes"), "AAEC/w==");
  assert.deepEqual(v.get("json"), { a: [1, 2] });
  assert.equal(v.get("xml"), "<a><b>1</b></a>");
  assert.equal(v.get("list"), '["x","y"]');
  assert.equal(v.getTyped("list").valueInfo.serializationDataFormat, "application/json");
  assert.equal(Object.keys(v.getAll()).length, 13);
});

await check("file-read", async () => {
  const file = tasks["ec-a"].task.variables.get("file");
  assert.equal(file.filename, "start.bin");
  assert.deepEqual((await file.load()).content, BLOB);
});

await check("extendLock", async () => {
  const { task, service } = tasks["ec-a"];
  const before = await lockMillis(task.id);
  await service.extendLock(task, 90000);
  const delta = (await lockMillis(task.id)) - before;
  assert.ok(delta > 50000, `delta ${delta}`);
});

await check("unlock-and-lock", async () => {
  const { task, service } = tasks["ec-b"];
  await service.unlock(task);
  assert.equal((await view(task.id)).workerId, null);
  await service.lock(task, 30000);
  assert.equal((await view(task.id)).workerId, "js-worker");
  await service.unlock(task);
  tasks["ec-b"] = await one("ec-b");
  assert.equal(tasks["ec-b"].task.id, task.id);
});

await check("handleFailure-retries", async () => {
  const b = tasks["ec-b"];
  const start = Date.now();
  await b.service.handleFailure(b.task,
    { errorMessage: "broke", errorDetails: "stack\ntrace", retries: 2, retryTimeout: 2000 });
  const again = await one("ec-b");
  const waited = again.at - start;
  assert.ok(waited > 1800 && waited < 5000, `waited ${waited}`);
  assert.equal(again.task.retries, 2);
  assert.equal(again.task.errorMessage, "broke");
  assert.equal(again.task.errorDetails, "stack\ntrace");
  await again.service.handleFailure(again.task, { errorMessage: "dead", retries: 0, retryTimeout: 0 });
  assert.equal((await take(1, 1500, ["ec-b"])).length, 0);
  assert.equal((await incidents(pid)).length, 1);
  await rest("PUT", `/external-task/${b.task.id}/retries`, { retries: 1 });
  tasks["ec-b"] = await one("ec-b");
  assert.equal((await incidents(pid)).length, 0);
});

await check("topic-options", async () => {
  const { task, service } = tasks["ec-a"];
  await service.unlock(task);
  const got = await take(1, 5000, ["ec-a"], {
    variables: ["int", "string"],
    includeExtensionProperties: true,
    processDefinitionKey: "ec-clients",
    processDefinitionVersionTag: "v1",
    processVariables: { int: 42 },
    withoutTenantId: true,
  }, undefined, { sorting: [{ sortBy: "createTime", sortOrder: "desc" }] });
  assert.equal(got.length, 1);
  assert.deepEqual(Object.keys(got[0].task.variables.getAll()).sort(), ["int", "string"]);
  assert.equal(got[0].task.extensionProperties.colour, "blue");
  tasks["ec-a"] = got[0];
});

await check("complete-variables", async () => {
  const out = new Variables()
    .set("string", "out")
    .set("int", -1)
    .set("long", -5000000000)
    .set("double", 1.5)
    .set("bool", false)
    .set("date", new Date(DATE))
    .set("nil", null)
    .set("json", { z: null })
    .setTyped("short", { type: "Short", value: -7 })
    .setTyped("bytes", { type: "Bytes", value: "CQg=" })
    .setTyped("xml", { type: "Xml", value: "<z/>" })
    .setTyped("list", {
      type: "Object",
      value: '["q"]',
      valueInfo: { serializationDataFormat: "application/json", objectTypeName: "java.util.ArrayList" },
    });
  out.set("out", await new File({ localPath: LOCAL, mimetype: "text/xml" }).load());
  const a = tasks["ec-a"];
  await a.service.complete(a.task, out);
  const vs = await rest("GET", `/process-instance/${pid}/variables?deserializeValues=false`);
  const types = {
    string: "String", int: "Integer", long: "Long", short: "Short", double: "Double",
    bool: "Boolean", date: "Date", nil: "Null", bytes: "Bytes", json: "Json", xml: "Xml",
    list: "Object", file: "File", out: "File",
  };
  for (const [name, type] of Object.entries(types)) assert.equal(vs[name].type, type, name);
  const b = tasks["ec-b"];
  await b.service.complete(b.task, undefined, new Variables().set("localOnly", "l"));
  tasks["ec-c"] = await one("ec-c");
  const v = tasks["ec-c"].task.variables;
  assert.equal(v.get("string"), "out");
  assert.equal(v.get("long"), -5000000000);
  assert.equal(v.get("date").getTime(), Date.parse(DATE));
  assert.deepEqual(v.get("json"), { z: null });
  assert.equal(v.get("localOnly"), undefined);
  const file = v.get("out");
  assert.equal(file.filename, "ec.bpmn");
  assert.equal(file.mimetype ?? file.mimeType, "text/xml");
  assert.deepEqual((await file.load()).content, await readFile(LOCAL));
  assert.deepEqual((await v.get("file").load()).content, BLOB);
});

await check("handleBpmnError", async () => {
  const c = tasks["ec-c"];
  // a file read from the engine is sent back as it is
  const again = await c.task.variables.get("file").load();
  await c.service.handleBpmnError(c.task, "NOPE", "boom",
    new Variables().set("why", "because").set("copy", again));
  tasks["ec-d"] = await one("ec-d");
  const v = tasks["ec-d"].task.variables;
  assert.equal(v.get("code"), "NOPE");
  assert.equal(v.get("msg"), "boom");
  assert.equal(v.get("why"), "because");
  assert.deepEqual((await v.get("copy").load()).content, BLOB);
});

// last, so that a refusal leaves the task for the next check
await check("complete-file-variable", async () => {
  const d = tasks["ec-d"];
  const file = await new File({ localPath: LOCAL }).load();
  await d.service.complete(d.task, new Variables().set("file", file));
});

await check("complete-ends-instance", async () => {
  const d = tasks["ec-d"];
  const open = await rest("GET", `/external-task/count?topicName=ec-d&processInstanceId=${pid}`);
  if (open.count) await d.service.complete(d.task);
  assert.equal((await rest("GET", `/process-instance?processInstanceIds=${pid}`)).length, 0);
});

await check("unknown-task-error", async () => {
  const d = tasks["ec-d"];
  await assert.rejects(d.service.complete(d.task),
    (e) => e.httpStatusCode === 404 && /does not exist/.test(e.engineMsg));
});

console.log(`${failures} failed`);
process.exit(failures ? 1 : 0);
