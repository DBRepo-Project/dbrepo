import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import {runInNewContext} from 'node:vm'
import {createPinia} from 'pinia'
import {parse} from 'vue/compiler-sfc'
import {useCacheStore} from '../stores/cache.js'

function loadOptions(path, globals = {}) {
  const source = readFileSync(new URL('../' + path, import.meta.url), 'utf8')
  const {descriptor, errors} = parse(source, {filename: path})
  assert.deepEqual(errors, [])

  const imports = /^import (.+?) from .*$/gm
  const bindings = Object.fromEntries(Array.from(descriptor.script.content.matchAll(imports))
    .flatMap(([, names]) => names.replace(/[{}]/g, '').split(',').map(name => [name.trim(), {}])))
  const script = descriptor.script.content
    .replace(imports, '')
    .replace('import.meta.server', 'false')
    .replace('export default', '')
  return runInNewContext(`(${script})`, {
    ...bindings,
    useUserService: () => ({
      hasReadAccess: access => access?.type === 'read',
      hasWriteAccess: (table, access) => access?.type === 'write_all'
    }),
    makeError: status => ({status}),
    ...globals
  })
}

const databasePath = 'pages/database/[database_id]/'
const reads = [
  [databasePath + 'info.vue', 'canViewInfo'],
  [databasePath + 'table/index.vue', 'canView'],
  [databasePath + 'table/[table_id]/info.vue', 'canViewInfo'],
  [databasePath + 'table/[table_id]/schema.vue', 'canViewSchema'],
  [databasePath + 'table/[table_id]/data.vue', 'canViewTableData'],
  [databasePath + 'view/index.vue', 'canView'],
  [databasePath + 'view/[view_id]/info.vue', 'canViewInfo'],
  [databasePath + 'view/[view_id]/schema.vue', 'canViewSchema'],
  [databasePath + 'view/[view_id]/data.vue', 'canReadData'],
  [databasePath + 'subset/index.vue', 'canView'],
  [databasePath + 'subset/[subset_id]/info.vue', 'canViewInfo'],
  [databasePath + 'subset/[subset_id]/data.vue', 'canViewSubsetData'],
  ['components/database/DatabaseToolbar.vue', 'canViewSubsets'],
  ['components/table/TableToolbar.vue', 'canViewData'],
  ['components/table/TableToolbar.vue', 'canViewSchema'],
  ['components/view/ViewToolbar.vue', 'canViewData'],
  ['components/view/ViewToolbar.vue', 'canViewSchema'],
  ['components/subset/SubsetToolbar.vue', 'canViewData']
]

function context({user = {preferred_username: 'reader'}, roles = ['system'], access = null, isPublic = false} = {}) {
  const resource = {owner: {username: 'owner'}, is_public: isPublic, is_schema_public: isPublic}
  const cacheStore = useCacheStore(createPinia())
  cacheStore.setUser(user)
  cacheStore.setRoles(roles)
  cacheStore.setAccess(access)
  return {
    database: resource, table: resource, view: resource, subset: resource,
    cacheStore, cacheUser: user, roles, access, hasReadAccess: Boolean(access),
    loading: false
  }
}

test('system users can read private resources without a database grant', () => {
  const instance = context()
  for (const [component, check] of reads) {
    assert.equal(loadOptions(component).computed[check].call(instance), true, `${component} ${check}`)
  }
  assert.equal(instance.cacheStore.getAccess, null)
})

test('ordinary readers still need a grant and anonymous users can browse public resources', () => {
  for (const [component, check] of reads) {
    const canRead = loadOptions(component).computed[check]
    assert.ok(!canRead.call(context({roles: ['view-table-data']})), `${component} ${check}`)
    assert.ok(!canRead.call(context({user: null})), `${component} ${check} with stale roles`)
    assert.ok(canRead.call(context({roles: ['view-table-data'], access: {type: 'read'}})), `${component} ${check} with grant`)
    assert.ok(canRead.call(context({user: null, roles: [], isPublic: true})), `${component} ${check} when public`)
  }
})

test('the layout allows system users to open private details and still displays API errors', () => {
  const error = loadOptions('layouts/default.vue').computed.error
  for (const resource of ['table', 'view', 'subset']) {
    const system = context()
    const reader = context({roles: []})
    const only = instance => ({cacheUser: instance.cacheUser, cacheStore: instance.cacheStore, [resource]: instance[resource]})
    assert.equal(error.call(only(system)), null)
    assert.equal(error.call(only(reader)).status, 403)
    const databaseError = {status: 404}
    assert.equal(error.call({...only(system), databaseError}), databaseError)
  }
})

test('system read access does not permit inserting table rows or persisting subsets', () => {
  const instance = context({roles: ['system', 'insert-table-data', 'persist-query']})
  assert.equal(loadOptions(databasePath + 'table/[table_id]/data.vue').computed.canAddTuple.call(instance), false)
  assert.equal(loadOptions('components/subset/SubsetToolbar.vue').computed.canPersistQuery.call(instance), false)
})

test('a missing database grant clears access and an earlier lookup cannot restore it', async () => {
  let resolveEarlier
  const earlier = new Promise(resolve => { resolveEarlier = resolve })
  const accessService = {
    findOne: databaseId => databaseId === 'previous' ? earlier : Promise.reject(new Error('Grant not found'))
  }
  const routeChanged = loadOptions('layouts/default.vue', {useAccessService: () => accessService})
    .watch['$route.params'].handler

  const instance = context({access: {type: 'write_all'}})
  instance.cacheStore.setRouteDatabase = async () => {}
  let cancelEarlier
  routeChanged.call(instance, {database_id: 'previous'}, {}, cancel => { cancelEarlier = cancel })
  cancelEarlier()
  routeChanged.call(instance, {database_id: 'private'}, {database_id: 'previous'}, () => {})
  resolveEarlier({type: 'write_all'})

  await new Promise(resolve => setImmediate(resolve))
  assert.equal(instance.cacheStore.getAccess, null)
  assert.equal(instance.cacheStore.isSystemUser, true)
})
