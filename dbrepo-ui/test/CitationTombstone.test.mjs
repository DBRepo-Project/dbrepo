import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {createRequire} from 'node:module'
import test from 'node:test'
import {runInNewContext} from 'node:vm'
import {compile, createSSRApp, h} from 'vue'
import {renderToString} from 'vue/server-renderer'
import {parse} from '@vue/compiler-sfc'
import {transformSync} from 'esbuild'

const require = createRequire(import.meta.url)
const read = path => readFileSync(new URL(path, import.meta.url), 'utf8')
const citation = {
  id: 'published', type: 'subset', database_id: 'db', query_id: 'query',
  data_unavailable_at: '2026-01-03T02:01:00Z', titles: [{title: 'Survey'}], descriptions: [], creators: []
}

for (const kind of ['database', 'table', 'view', 'subset']) {
  test(`${kind} PID landing page renders citation independently of the live resource`, async () => {
    const prefix = kind === 'database' ? '' : `${kind}/[${kind}_id]/`
    const {descriptor} = parse(read(`../pages/database/[database_id]/${prefix}info.vue`))
    const page = createSSRApp({
      render: compile(descriptor.template.content, {isCustomElement: tag => tag !== 'Summary'}),
      data: () => ({identifier: citation}),
      components: {Summary: {props: ['identifier'], render() { return h('article', this.identifier.titles[0].title) }}}
    })
    assert.equal(await renderToString(page), '<article>Survey</article>')
  })
}

test('citation summary shows when and why the cited data became unavailable', async () => {
  const {descriptor} = parse(read('../components/identifier/Summary.vue'))
  const messages = JSON.parse(read('../locales/en-US.json')).pages.identifier.unavailable
  const page = createSSRApp({
    render: compile(descriptor.template.content, {isCustomElement: () => true}),
    data: () => ({identifier: citation, loading: false, canCitation: true, hasLicenses: false, publication: '2024', identifierLang: null}),
    methods: {language: () => null, formatTimestampUTCLabel: date => date}
  })
  page.config.globalProperties.$t = (key, args) => key.endsWith('unavailable.detail')
    ? messages.detail.replace('{date}', args.date) : key.endsWith('unavailable.title') ? messages.title : key
  const html = await renderToString(page)
  assert.ok(html.includes('Cited data permanently unavailable'))
  assert.ok(html.includes('purged data required for this citation on 2026-01-03T02:01:00Z'))
  assert.ok(html.includes('Survey'))
})

test('citation metadata links remain available and downloads follow the selected PID', () => {
  const script = read('../composables/identifier-service.ts').replace("import {axiosErrorToApiError} from '@/utils'", '')
  const js = transformSync(script, {loader: 'ts', format: 'cjs'}).code
  const sandbox = {module: {exports: {}}, require, useRuntimeConfig: () => ({public: {api: {client: ''}}})}
  runInNewContext(js, sandbox)
  const service = sandbox.module.exports.useIdentifierService()
  const available = {...citation, id: 'available', data_unavailable_at: null}
  const head = service.identifiersToServerHead([available, citation], citation)
  assert.ok(head.link.some(link => link.rel === 'cite-as' && link.href === '/pid/published'))
  assert.ok(head.link.some(link => link.rel === 'describedby'))
  assert.ok(!head.link.some(link => link.rel === 'item'))
  const activeHead = service.identifiersToServerHead([available, citation])
  assert.ok(activeHead.link.some(link => link.rel === 'item' && link.href === '/api/v1/database/db/subset/query/data'))
})
