import assert from "node:assert/strict";

// Runs through the frontend's /api proxy. Creates only its own disposable local fixtures.
const base = process.env.TEST_BASE_URL ?? "http://127.0.0.1:5173";
const email = process.env.TEST_EMAIL;
const password = process.env.TEST_PASSWORD;
if (!email || !password)
  throw new Error("Set TEST_EMAIL and TEST_PASSWORD for a local test account.");
if (!["localhost", "127.0.0.1"].includes(new URL(base).hostname))
  throw new Error("Smoke test is restricted to localhost.");
let token;
let cookie;
let space;
const remaining = new Map();
let assertions = 0;
async function request(path, method = "GET", body, expected = 200) {
  const response = await fetch(`${base}/api/v1${path}`, {
    method,
    headers: {
      ...(body ? { "Content-Type": "application/json" } : {}),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(cookie ? { Cookie: cookie } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  for (const value of response.headers.getSetCookie())
    if (value.startsWith("concordia_cloud_cowork_refresh="))
      cookie = value.split(";")[0];
  const result = await response.json();
  assert.equal(response.status, expected, `${method} ${path}: ${result.code}`);
  assertions++;
  if (expected < 400) {
    assert.equal(result.code, "OK");
    assertions++;
  }
  return result;
}
try {
  token = (await request("/auth/login", "POST", { email, password })).data
    .accessToken;
  assert.ok(cookie);
  assertions++;
  token = (await request("/auth/refresh", "POST")).data.accessToken;
  space = (
    await request(
      "/workspaces",
      "POST",
      {
        name: `Web smoke ${Date.now()}`,
        description: "Automated disposable frontend-proxy test",
      },
      201,
    )
  ).data;
  const path = `/workspaces/${space.id}/nodes`;
  const folder = (
    await request(
      path,
      "POST",
      { name: "smoke-folder", type: "FOLDER", parentId: null },
      201,
    )
  ).data;
  remaining.set(folder.id, folder.rowVersion);
  const doc = (
    await request(
      path,
      "POST",
      { name: "smoke-doc", type: "DOCUMENT", parentId: folder.id },
      201,
    )
  ).data;
  remaining.set(doc.id, doc.rowVersion);
  assert.equal(
    (await request(`${path}?parentId=${folder.id}&limit=100&afterId=0`)).data[0]
      .id,
    doc.id,
  );
  assertions++;
  const duplicate = await request(
    path,
    "POST",
    { name: "smoke-doc", type: "DOCUMENT", parentId: folder.id },
    409,
  );
  assert.equal(duplicate.code, "DOCUMENT_ALREADY_EXISTED");
  assertions++;
  const renamed = (
    await request(`${path}/${doc.id}/name`, "PATCH", {
      name: "renamed-doc",
      rowVersion: 0,
    })
  ).data;
  remaining.set(doc.id, renamed.rowVersion);
  assert.equal(renamed.rowVersion, 1);
  assertions++;
  assert.equal(
    (
      await request(
        `${path}/${doc.id}/name`,
        "PATCH",
        { name: "stale", rowVersion: 0 },
        409,
      )
    ).code,
    "DOCUMENT_VERSION_CONFLICT",
  );
  assertions++;
  const moved = (
    await request(`${path}/${doc.id}/parent`, "PATCH", {
      targetParentId: null,
      rowVersion: 1,
    })
  ).data;
  remaining.set(doc.id, moved.rowVersion);
  assert.equal(moved.path, `w${space.id}.n${doc.id}`);
  assertions++;
  assert.equal(
    (
      await request(
        `${path}/${doc.id}?rowVersion=${moved.rowVersion}`,
        "DELETE",
      )
    ).data,
    true,
  );
  remaining.delete(doc.id);
  assertions++;
  await request(
    `${path}/${doc.id}?rowVersion=${moved.rowVersion}`,
    "DELETE",
    undefined,
    404,
  );
  await request(`${path}/${folder.id}?rowVersion=0`, "DELETE");
  remaining.delete(folder.id);
  assert.deepEqual((await request(path)).data, []);
  assertions++;
  console.log(
    `PASS: ${assertions} live API assertions through ${base}; no tokens logged.`,
  );
} finally {
  if (space) {
    // IDs come only from this run's successful creates. Never enumerate/delete user workspaces.
    for (const [id, version] of [...remaining].reverse()) {
      await request(
        `/workspaces/${space.id}/nodes/${id}?rowVersion=${version}`,
        "DELETE",
      );
    }
    await request(`/workspaces/${space.id}`, "DELETE");
    console.log(
      `Fixture nodes removed; test workspace ${space.id} archived by the normal API.`,
    );
  }
  if (cookie) await request("/auth/logout", "POST");
}
