import {test, expect} from '@playwright/test'

test('secondary replica still permits READ and revoke but never offers write grants', async ({page}) => {
  const database = {id: 'db', name: 'Replica', owner: {username: 'owner'}, tables: [], identifiers: [],
    creation_location: 'https://primary.example', is_public: false, is_schema_public: false,
    accesses: [{user: {username: 'reader', qualified_name: 'Reader'}, type: 'read'}]}
  await page.route('**/api/v1/**', route => route.fulfill({json: route.request().url().endsWith('/user')
    ? [{username: 'reader', qualified_name: 'Reader'}] : database}))
  await page.goto('/')
  await page.getByRole('row').filter({hasText: 'Reader'}).getByRole('button', {name: 'Modify'}).click()
  await page.getByRole('dialog').getByRole('combobox').click()
  await expect(page.getByRole('option')).toHaveCount(2)
  await expect(page.getByRole('option', {name: 'Read all contents', exact: true})).toBeVisible()
  await expect(page.getByRole('option', {name: 'No access', exact: true})).toBeVisible()
})

test('system administrator can restrict another owner’s replica from Settings', async ({page}) => {
  const database = {id: 'db', name: 'Replica', owner: {username: 'other'}, tables: [], views: [], identifiers: [],
    accesses: [], creation_location: 'https://source.example', replica_private: false}
  let writes = 0
  await page.route('**/api/v1/**', route => {
    if (route.request().method() === 'PUT') {
      expect(new URL(route.request().url()).pathname).toBe('/api/v1/database/db/replica/privacy')
      database.replica_private = true
      writes++
      return route.fulfill({status: 204})
    }
    return route.fulfill({json: database})
  })
  await page.goto('/?roles=system')
  await page.getByRole('button', {name: 'Make this replica private'}).click()
  await expect(page.getByRole('button', {name: 'This replica is private'})).toBeDisabled()
  await page.reload()
  await expect(page.getByRole('button', {name: 'This replica is private'})).toBeDisabled()
  expect(writes).toBe(1)
})
