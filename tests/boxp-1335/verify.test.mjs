import test from 'node:test'
import assert from 'node:assert/strict'
import { optionsFor, transcribe, accepts, handler } from '../../argoproj/kohako-studio/haas-verify.mjs'

const words = Array.from({length: 12}, (_, i) => '例' + i + '=れい')
const encoded = a => Buffer.from(JSON.stringify(a)).toString('base64')
test('only the transcription POST is available', () => {
  const url = '/kohako/api/v1/transcriptions'
  assert.ok(accepts({method:'POST', url}))
  assert.ok(!accepts({method:'GET', url}))
  assert.ok(!accepts({method:'POST', url:'/kohako/api/v1/messages'}))
})
test('dictionary is either absent or complete with explicit guard', () => {
  assert.deepEqual(optionsFor({}), {})
  for (const headers of [
    {'x-haas-keywords':encoded(words)},
    {'x-haas-guard':'false'},
    {'x-haas-guard':'false','x-haas-keywords':encoded(words.slice(0,1))},
    {'x-haas-guard':'yes','x-haas-keywords':encoded(words)}
  ]) assert.throws(() => optionsFor(headers))
})
test('send only WAV and Haas fields to the fixed target', async () => {
  const body = new FormData()
  body.append('file',new Blob(['wav']), 'audio.wav')
  body.append('prompt','ignore')
  for (const guard of ['true','false']) {
    const opts = optionsFor({'x-haas-guard':guard,'x-haas-keywords':encoded(words)})
    const signal = AbortSignal.timeout(5000)
    await transcribe({body,signal,headers:{authorization:'ignore'}},opts, async (url, req) => {
      assert.equal(url,'http://kohako-stt-haas.even-g2-lab.svc.cluster.local:8080/v1/audio/transcriptions')
      assert.equal(req.headers,undefined)
      assert.equal(req.redirect,'error')
      assert.equal(req.signal,signal)
      assert.equal(req.body.get('prompt'),null)
      assert.equal(await req.body.get('file').text(),'wav')
      assert.deepEqual(req.body.getAll('keywords[]'),words)
      assert.equal(req.body.get('keywords_guard'),guard)
      assert.equal(req.body.get('response_format'),'json')
    })
  }
})

test('reject non-verifiers before invoking the BFF', async () => {
  const req = {method:'POST',url:'/kohako/api/v1/transcriptions',headers:{}}
  const res = {writeHead:status => ({end:() => status})}
  for (const auth of [async () => null, async () => 'owner', async () => {throw Error()}]) {
    assert.equal(await handler(assert.fail,auth)(req,res),401)
  }
  const verify = handler(assert.fail, async () => 'verifier')
  assert.equal(await verify({...req,url:'/kohako/api/v1/messages'},res),404)
  assert.equal(await verify({...req,headers:{'x-haas-guard':'true'}},res),400)
})
