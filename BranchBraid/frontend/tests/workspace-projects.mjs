import assert from "node:assert/strict";
import { once } from "node:events";
import { preview } from "vite";
import { chromium } from "playwright-core";

// Use a built app on loopback. The mocked API preserves state across page reloads.
const app = await preview({ preview: { host: "127.0.0.1", port: 0 } });
const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
try {
  const url = `http://127.0.0.1:${app.httpServer.address().port}/workspace`;
  for (const width of [1440, 390]) {
    const page = await browser.newPage({ viewport: { width, height: 900 } });
    const repos = [];
    let saved = null;
    let setupState = "inactive";
    const proposal = { repositoryUrl: "https://github.com/example/compiler", branch: "feature/docs", head: "a".repeat(40) };
    let firstKey = null;
    let lostFirstResponse = false;
    await page.route("**/v1/**", async route => {
      const request = route.request();
      const path = new URL(request.url()).pathname;
      const send = (json, status = 200) => route.fulfill({ json, status });
      if (path === "/v1/auth/session") return send({email:"reader@example.test",displayName:"Reader"});
      if (path === "/v1/auth/csrf") return send({headerName:"X-CSRF",token:"test-value"});
      if (path === "/v1/github/connections") return send(repos);
      if (path === "/v1/projects" && request.method() === "GET") return send(saved ? [saved] : []);
      if (saved && path === `/v1/projects/${saved.id}/setup` && request.method() === "GET") return send({ state: setupState, ...proposal });
      assert.equal(request.headers()["x-csrf"], "test-value");
      if (saved && path === `/v1/projects/${saved.id}/setup`) {
        if (request.method() === "DELETE") { setupState = "inactive"; return route.fulfill({ status: 204 }); }
        assert.equal(request.method(),"POST");
        setupState = "waiting";
        return send({token:"bbs_"+"x".repeat(43)},201);
      }
      if (saved && path === `/v1/projects/${saved.id}/setup/approve`) {
        assert.equal(setupState,"proposed");
        assert.deepEqual(request.postDataJSON(),proposal);
        saved.bound = true;
        repos.push({repositoryId:"42",fullName:"example/compiler",branch:"feature/docs",commit:"a".repeat(40),privateRepository:false});
        return route.fulfill({status:204});
      }
      if (path === "/v1/projects" && request.method() === "POST") {
        assert.match(request.headers()["idempotency-key"], /^[a-f0-9-]{36}$/);
        assert.equal(request.postDataJSON().name, "Compiler");
        if (!lostFirstResponse) {
          firstKey = request.headers()["idempotency-key"];
          saved = {id:"00000000-0000-4000-8000-000000000001",name:"Compiler",bound:false};
          lostFirstResponse = true;
          return route.abort();
        }
        assert.equal(request.headers()["idempotency-key"], firstKey);
        return send(saved);
      }
      assert.equal(path, `/v1/projects/${saved.id}/connection`);
      assert.equal(request.method(),"PUT");
      assert.deepEqual(request.postDataJSON(), {repositoryId:"42",branch:"feature/docs"});
      saved.bound = true;
      return send(saved);
    });
    await page.goto(url);
    const projects = page.getByRole("region", {name:"Projects", exact:true});
    await projects.getByLabel("Project name").fill("Compiler");
    const create = projects.getByRole("button",{name:"Create project"});
    await create.click();
    await projects.getByRole("alert").waitFor();
    await create.click();
    await projects.getByText("No repository linked",{exact:true}).waitFor();
    assert.equal(await projects.getByRole("heading",{name:"Compiler"}).count(),1);
    assert.equal(await projects.getByRole("link",{name:"Connect a repository"}).getAttribute("href"),"/connect-repository");
    await projects.getByRole("button",{name:"Agent setup"}).click();
    await projects.getByRole("button",{name:"Create setup link"}).click();
    assert.match(await projects.getByLabel("Setup link",{exact:true}).inputValue(),/\/project-setup#bbs_/);
    await projects.getByRole("button",{name:"Revoke setup"}).click();
    await projects.getByRole("button",{name:"Create setup link"}).click();
    await projects.getByRole("button",{name:"Revoke setup"}).waitFor();
    if (width !== 390) repos.push({repositoryId:"42",fullName:"example/compiler",branch:"feature/docs",commit:"a".repeat(40),privateRepository:false});
    await page.reload();
    if (width === 390) {
      setupState = "proposed";
      await projects.getByRole("button",{name:"Agent setup"}).click();
      await projects.getByText(proposal.head,{exact:true}).waitFor();
      assert.equal(saved.bound,false);
      await projects.getByRole("button",{name:"Approve and index"}).click();
    } else {
      await projects.getByRole("combobox").selectOption({label:"example/compiler · feature/docs"});
      await projects.getByRole("button",{name:"Link branch"}).click();
    }
    await projects.getByText("Repository linked",{exact:true}).waitFor();
    await page.getByRole("link",{name:"View indexing",exact:true}).waitFor();
    await page.reload();
    await projects.getByText("Repository linked",{exact:true}).waitFor();
    assert.equal(await projects.evaluate(el => el.scrollWidth <= el.clientWidth),true);
    await page.close();
  }
  const impactPage = await browser.newPage({ viewport: { width: 390, height: 900 } });
  const pin = (id, name, branch, hex) => ({
    repositoryId: id, fullName: name, branch, commit: hex.repeat(40), activeCommit: hex.repeat(40), privateRepository: false,
  });
  await impactPage.route("**/v1/**", async route => {
    const url = new URL(route.request().url());
    if (url.pathname === "/v1/auth/session") return route.fulfill({ json: { email: "reader@example.test" } });
    if (url.pathname === "/v1/github/connections") return route.fulfill({ json: [
      pin("5", "demo/provider", "baseline", "a"), pin("5", "demo/provider", "proposed", "b"),
      pin("6", "demo/client", "main", "c"),
    ] });
    assert.equal(url.pathname, "/v1/github/api-impact");
    assert.equal(url.searchParams.get("beforeCommit"), "a".repeat(40));
    assert.equal(url.searchParams.get("afterCommit"), "b".repeat(40));
    assert.equal(url.searchParams.get("clientCommit"), "c".repeat(40));
    assert.equal(url.searchParams.get("route"), "/api/session");
    return route.fulfill({ json: {
      removedFields: ["expires_at"], addedFields: ["expiresAt"], scannedFiles: 1,
      incompleteSource: false, truncated: false, evidence: [
        { path: "src/session.ts", requestLine: 2, fieldLine: 4, field: "expires_at" },
      ],
    } });
  });
  await impactPage.goto(new URL("/api-impact?repository=5&branch=proposed", url).href);
  await impactPage.getByLabel("Baseline provider branch").selectOption({ label: "demo/provider / baseline (aaaaaaa)" });
  await impactPage.getByLabel("Client repository and branch").selectOption({ label: "demo/client / main (ccccccc)" });
  await impactPage.getByLabel("GET endpoint path").fill("/api/session");
  await impactPage.getByRole("button", { name: "Compare snapshots" }).click();
  const evidenceLink = await impactPage.getByRole("link", { name: "src/session.ts:4" }).getAttribute("href");
  const evidence = new URL(evidenceLink, url);
  assert.equal(evidence.pathname, "/source-evidence");
  assert.equal(evidence.searchParams.get("repository"), "6");
  assert.equal(evidence.searchParams.get("commit"), "c".repeat(40));
  assert.equal(evidence.searchParams.get("start"), "4");
  await impactPage.close();
  console.log("Cross-repository comparison and pinned source links passed on mobile.");
  console.log("Project creation, retry, reload and later binding passed at desktop and mobile widths.");
} finally {
  await browser.close();
  const closed = once(app.httpServer,"close");
  app.httpServer.close();
  await closed;
}
