// Teste local do Worker (sem rede): stub de fetch captura a URL consultada.
// Rodar: node worker/worker.test.mjs
import worker from "./worker.js";
import assert from "node:assert";

const chamadas = [];
globalThis.fetch = async (url) => {
  chamadas.push(String(url));
  return new Response(JSON.stringify({ matches: [], standings: [{ type: "TOTAL", table: [] }] }), {
    status: 200,
    headers: { "Content-Type": "application/json" },
  });
};
const env = { FOOTBALL_DATA_TOKEN: "token-de-teste-local" };
const chamar = async (qs) => {
  chamadas.length = 0;
  const res = await worker.fetch(new Request(`https://worker.local/?${qs}`), env);
  return { status: res.status, corpo: await res.json(), url: chamadas[0] || null };
};

// 1) Sem season -> temporada do contrato 2027
let r = await chamar("endpoint=fd-matches");
assert.equal(r.status, 200);
assert.equal(r.corpo.temporada, 2027);
assert.ok(r.url.includes("/competitions/BSA/matches?season=2027"), r.url);
console.log("OK 1 fd-matches sem season ->", r.url);

r = await chamar("endpoint=fd-standings");
assert.equal(r.corpo.temporada, 2027);
assert.ok(r.url.includes("/competitions/BSA/standings?season=2027"), r.url);
console.log("OK 1b fd-standings sem season ->", r.url);

// status expõe o contrato
r = await chamar("endpoint=status");
assert.equal(r.corpo.temporadaPadrao, 2027);
assert.equal(r.corpo.editionIdPadrao, "brasileirao-serie-a-2027");
console.log("OK 1c status temporadaPadrao/editionIdPadrao ->", r.corpo.temporadaPadrao, r.corpo.editionIdPadrao);

// 2) season=2026 explícito -> comportamento idêntico ao anterior
r = await chamar("endpoint=fd-matches&season=2026");
assert.equal(r.corpo.temporada, 2026);
assert.ok(r.url.includes("/competitions/BSA/matches?season=2026"), r.url);
console.log("OK 2 fd-matches season=2026 ->", r.url);

r = await chamar("endpoint=fd-standings&season=2026");
assert.equal(r.corpo.temporada, 2026);
assert.ok(r.url.includes("/competitions/BSA/standings?season=2026"), r.url);
console.log("OK 2b fd-standings season=2026 ->", r.url);

// 3) season inválido continua rejeitado, sem consultar a API
for (const invalida of ["abc", "1999", "2101", "2026.5"]) {
  r = await chamar(`endpoint=fd-matches&season=${invalida}`);
  assert.equal(r.corpo.details, "Temporada inválida", invalida);
  assert.equal(r.url, null, invalida);
  console.log(`OK 3 season=${invalida} rejeitado (${r.status}) sem chamada externa`);
}

console.log("TODOS OS TESTES PASSARAM");
