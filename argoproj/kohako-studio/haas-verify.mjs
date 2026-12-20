// Stage 1 only. Reuse the Studio BFF's verifier and PCM handling, without
// starting its normal server, mounting user data or providing Hermes access.
import { createServer } from 'node:http'

const target = 'http://kohako-stt-haas.even-g2-lab.svc.cluster.local:8080/v1/audio/transcriptions'
export const accepts = req => req.method === 'POST' && req.url === '/kohako/api/v1/transcriptions'

export function optionsFor(headers) {
  const encoded = headers['x-haas-keywords']
  const guard = headers['x-haas-guard']
  if (encoded === undefined && guard === undefined) return {}
  if (!['true', 'false'].includes(guard) || typeof encoded !== 'string' || encoded.length > 4096)
    throw Error('invalid dictionary options')
  const words = JSON.parse(Buffer.from(encoded, 'base64').toString())
  if (!Array.isArray(words) || words.length !== 12 ||
      !words.every(w => typeof w === 'string' && /^[\p{L}\p{N}ー]{1,32}=[ぁ-ゖー]{1,64}$/u.test(w)))
    throw Error('invalid dictionary')
  return { words, guard }
}

export function transcribe({body, signal}, {words, guard}, send = fetch) {
  const form = new FormData()
  form.append('file', body.get('file'), 'audio.wav')
  form.append('response_format', 'json')
  if (words) {
    for (const word of words) form.append('keywords[]', word)
    form.append('keywords_guard', guard)
  }
  return send(target, {method:'POST', body:form, signal, redirect:'error'})
}

export function handler(createApp, auth, send) {
  return async (req, res) => {
    if (!accepts(req)) return res.writeHead(404).end()
    let principal
    try { principal = await auth({authorization:req.headers.authorization}) } catch {}
    if (principal !== 'verifier') return res.writeHead(401).end()
    let options
    try { options = optionsFor(req.headers) } catch { return res.writeHead(400).end() }
    // Per-request closure keeps the two dictionary modes separate.
    return createApp({
      authenticate: async () => principal,
      // The BFF gates STT on conversation availability. No conversation methods or credentials.
      conversations: {verifier: {}},
      sttUrl: 'http://haas.invalid',
      fetch: (_, init) => transcribe(init, options, send),
    })(req, res)
  }
}

if (import.meta.main) {
  const {createApp} = await import('/srv/bff/app.js')
  const {createAuth} = await import('/srv/bff/auth.js')
  const auth = createAuth({
    verifierEnabled:true, now:Date.now,
    verifierUsername:'system:serviceaccount:codex-workspace:codex-workspace',
  })
  createServer(handler(createApp, auth)).listen(8080, '0.0.0.0')
}
