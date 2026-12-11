import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

const source = readFileSync(new URL('../lib/commute-origin.ts', import.meta.url), 'utf8')
const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
const legacyKey = 'boss_map_commute_origin_v1'
const city = '南宁'
const oldPoint = { city, lng: 108.33, lat: 22.81, label: '旧起点' }
const newPoint = { city, lng: 108.39, lat: 22.82, label: '新起点' }

function createStore(fetch, storage = new Map()) {
  const exports = {}
  runInNewContext(outputText, {
    exports, fetch, URLSearchParams,
    require: (name) => name === '@/lib/api' ? { API_BASE: '' } : {},
    window: {
      addEventListener() {},
      localStorage: {
        getItem: (key) => storage.get(key) ?? null,
        setItem: (key, value) => storage.set(key, value),
        removeItem: (key) => storage.delete(key),
      },
    },
  })
  return exports
}

function deferred() {
  let resolve
  const promise = new Promise((done) => { resolve = done })
  return { promise, resolve }
}

function snapshot(point) {
  return {
    ok: true,
    json: async () => ({
      success: true,
      defaultCity: point ? city : '',
      byCity: point ? { [city]: point } : {},
      saved: point,
    }),
  }
}

test('a read started during a save waits and a delayed earlier read cannot restore stale data', async () => {
  const oldResponse = deferred()
  const saveStarted = deferred()
  const commit = deferred()
  let point = oldPoint
  let reads = 0
  const store = createStore(async (_url, options) => {
    if (options.method === 'PUT') {
      saveStarted.resolve()
      await commit.promise
      point = newPoint
    } else if (++reads === 1) {
      return oldResponse.promise
    }
    return snapshot(point)
  })

  const earlier = store.refreshCommuteOriginStore(true)
  const save = store.saveCommuteOriginByCoords(newPoint)
  await saveStarted.promise
  const during = store.refreshCommuteOriginStore(true)
  assert.equal(reads, 1)

  commit.resolve()
  assert.equal((await save).success, true)
  assert.equal((await during).byCity[city].label, newPoint.label)
  oldResponse.resolve(snapshot(oldPoint))
  await earlier
  assert.equal((await store.ensureCommuteOriginLoaded()).byCity[city].label, newPoint.label)
})

test('a clear requested during address resolution commits after the save', async () => {
  const saveStarted = deferred()
  const commit = deferred()
  const methods = []
  const store = createStore(async (_url, options) => {
    methods.push(options.method)
    if (options.method === 'PUT') {
      saveStarted.resolve()
      await commit.promise
      return snapshot(newPoint)
    }
    return snapshot(null)
  })

  const save = store.saveCommuteOriginByAddress(newPoint.label, city)
  await saveStarted.promise
  const clear = store.clearCommuteOrigin(city)
  await Promise.resolve()
  assert.deepEqual(methods, ['PUT'])

  commit.resolve()
  assert.equal((await save).success, true)
  assert.equal((await clear).success, true)
  assert.deepEqual(methods, ['PUT', 'DELETE'])
  assert.equal((await store.ensureCommuteOriginLoaded()).byCity[city], undefined)
})

test('legacy import requests a conditional write and keeps the old browser value on failure', async () => {
  const storage = new Map([[legacyKey, JSON.stringify({ ...oldPoint, queryCity: city })]])
  let migration
  const store = createStore(async (_url, options) => {
    if (options.method === 'PUT') {
      migration = JSON.parse(options.body)
      return { ok: false, json: async () => ({ success: false }) }
    }
    return snapshot(null)
  }, storage)

  await store.ensureCommuteOriginLoaded()
  assert.equal(migration.onlyIfAbsent, true)
  assert.equal(migration.city, city)
  assert.equal(storage.has(legacyKey), true)
})

test('clearing a point without an assigned city sends its empty key explicitly', async () => {
  let query
  const store = createStore(async (url) => {
    query = new URL(url, 'http://localhost').searchParams
    return snapshot(null)
  })
  assert.equal((await store.clearCommuteOrigin('')).success, true)
  assert.equal(query.get('city'), '')
})
