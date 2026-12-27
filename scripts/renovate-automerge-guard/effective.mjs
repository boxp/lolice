// BOXP-1475: Renovate 本体の規則計算で、更新の種類ごとの「実効の automerge」とブランチのまとまりを出す。
// 規則 (packageRules・major・preset・groupName) を自前で解釈すると本体とずれるので、固定版の Renovate の
// flattenUpdates をそのまま呼ぶ。registry には問い合わせない (版は架空の値)。
//
// usage: node effective.mjs --renovate DIR --config renovate.json --report extract.json [--strict FILE,FILE]
//   --strict は自動 merge してはいけないファイル (apiVersion の更新と脆弱性の更新まで見る)。DIR は node_modules/renovate。stdout に JSON 配列、失敗は exit 2 (fail-closed)。
import { readFile } from "node:fs/promises";
import path from "node:path";
import { pathToFileURL } from "node:url";

// 架空の新しい版。同じ依存の同じ種類の更新は同じ版になる (実際の Renovate と同じく 1 本の PR にまとまる)。
const version = (newMajor, newMinor, newPatch) => {
  const v = [newMajor, newMinor, newPatch].join(".");
  return { newMajor, newMinor, newPatch, newValue: v, newVersion: v };
};
const UPDATES = {
  major: { ...version(9999, 0, 0), isBreaking: true },
  minor: version(1, 9999, 0),
  patch: version(1, 1, 9999),
  pin: { ...version(1, 1, 1), isPin: true },
  pinDigest: { isPinDigest: true, newDigest: `sha256:${"a".repeat(64)}` },
  digest: { newDigest: `sha256:${"b".repeat(64)}` },
  replacement: { newName: "example.invalid/replacement", newValue: "1.0.0" },
  // 種類の分からない更新。どの種類の設定にも頼らず、既定の automerge がそのまま出る。
  unknown: { newValue: "unknown" },
};

// registry を調べるまで合うか分からない条件。架空の版では、合わないように見えてしまう。
const NEEDS_LOOKUP = ["matchNewValue", "matchCurrentAge", "matchConfidence", "matchSourceUrls", "matchJsonata", "matchIsBreaking"];

function fail(message) {
  console.error(`effective.mjs: ${message}`);
  process.exit(2);
}

try {
  const args = {};
  for (let i = 2; i < process.argv.length; i += 2) args[process.argv[i].replace(/^--/, "")] = process.argv[i + 1];
  for (const key of ["renovate", "config", "report"]) if (!args[key]) fail(`--${key} is required`);

  const strict = new Set((args.strict ?? "").split(",").filter(Boolean));

  const load = (rel) => import(pathToFileURL(path.resolve(args.renovate, "dist", rel)));
  // logger を初期化しないと、設定全体を含む trace が全部メモリに溜まる。
  process.env.LOG_LEVEL = "error";
  const { init } = await load("logger/index.js");
  await init();
  const { getConfig } = await load("config/defaults.js");
  const { migrateConfig } = await load("config/migration.js");
  const { massageConfig } = await load("config/massage.js");
  const { resolveConfigPresets } = await load("config/presets/index.js");
  const { mergeChildConfig } = await load("config/index.js");
  const { flattenUpdates } = await load("workers/repository/updates/flatten.js");

  const raw = JSON.parse(await readFile(args.config, "utf8"));
  const { migratedConfig } = migrateConfig(raw);
  const { config: resolved } = await resolveConfigPresets(massageConfig(migratedConfig), {});
  const base = {
    ...mergeChildConfig({ ...getConfig(), errors: [], warnings: [] }, resolved),
    semanticCommits: "disabled",
    repoIsOnboarded: true,
  };

  // 手動にする規則も、無関係の自動 merge を止め得る。承認か確認が要るファイルだけが対象なら影響しない。
  const onlyStrict = (rule) => rule.matchFileNames?.length > 0 && rule.matchFileNames.every((f) => strict.has(f));
  for (const [rules, risky] of [
    [base.packageRules ?? [], /"automerge":true/],
    // preset の monorepo のまとまりは配布元の URL で決まるが、承認が要るものは専用の groupName が後から上書きする。
    [migratedConfig.packageRules ?? [], /"automerge":true|"groupName":/],
    [(migratedConfig.packageRules ?? []).filter((r) => !onlyStrict(r)), /"automerge":false/],
  ]) {
    for (const rule of rules) {
      const key = NEEDS_LOOKUP.find((k) => k in rule);
      if (key && risky.test(JSON.stringify(rule))) fail(`${key} の規則が自動 merge か PR のまとまりを決めるので判定できない: ${JSON.stringify(rule)}`);
    }
  }

  const report = JSON.parse(await readFile(args.report, "utf8"));
  const extracted = Object.values(report.repositories ?? {})[0]?.packageFiles;
  if (!extracted || Object.keys(extracted).length === 0) fail("report has no packageFiles");

  // ファイルごとに計算し、使う値だけ残す (全体を一度に渡すと、更新ごとに設定全体の写しを持ちメモリが足りない)。
  // 更新どうしが影響し合うのは、同じ branchName にまとまる所だけ。
  async function branches(config, scenario) {
    const byBranch = new Map();
    for (const [manager, files] of Object.entries(extracted)) {
      // workflow の action は、サービスの Pod を入れ替えない。
      if (manager === "github-actions") continue;
      for (const file of files) {
        if (scenario === "vulnerability" && !strict.has(file.packageFile)) continue;
        // 同じファイルの同じ依存 (initContainer と container など) は結果が同じなので 1 回だけ計算する。
        const unique = [...new Map(file.deps.map((d) => [JSON.stringify([d.depName, d.packageName, d.currentValue, d.currentDigest, d.depType, d.datasource]), d])).values()]
          // apiVersion の更新は、自動 merge してはいけないファイルの分だけ見る。
          .filter((d) => strict.has(file.packageFile) || d.datasource !== "kubernetes-api");
        const deps = unique.map(({ skipReason, skipStage, ...dep }) => ({
          // 抽出時の skip は実行環境 (token の有無など) で変わるので、無視して「更新が来たら」を見る。
          // packageRules の enabled: false は flattenUpdates がもう一度適用して除く。
          ...dep,
          updates: Object.entries(UPDATES).map(([type, update]) => ({ ...update, guardType: type, updateType: type === "unknown" ? undefined : type })),
        }));
        for (const u of await flattenUpdates(config, { [manager]: [{ ...file, deps }] })) {
          const key = `${u.guardType}\n${u.branchName}`;
          if (!byBranch.has(key)) byBranch.set(key, { scenario, type: u.guardType, branch: u.branchName, upgrades: [] });
          byBranch.get(key).upgrades.push({ file: u.packageFile, dep: u.depName, manager, automerge: u.automerge ?? null });
        }
      }
    }
    // Renovate 本体 (generateBranchConfig) と同じく、全部の更新が automerge の時だけブランチも automerge。
    return [...byBranch.values()].map((b) => ({ ...b, automerge: b.upgrades.every((u) => u.automerge) }));
  }

  // 脆弱性の更新は、最後に当たる規則の force で vulnerabilityAlerts の設定が上書きされる。
  const vulnerable = {
    ...base,
    packageRules: [...(base.packageRules ?? []),
      { matchFileNames: ["**"], isVulnerabilityAlert: true, force: { ...base.vulnerabilityAlerts } }],
  };
  const result = [...await branches(base, "normal"), ...await branches(vulnerable, "vulnerability")];
  if (result.length === 0) fail("no branch was generated");
  process.stdout.write(JSON.stringify(result), () => process.exit(0));
} catch (err) {
  fail(err?.stack ?? String(err));
}
