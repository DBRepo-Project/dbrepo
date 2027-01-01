<template>
  <div class="replication-page">
    <div class="d-flex align-center mb-6">
      <div>
        <h1 class="text-h4">{{ $t('replication.title') }}</h1>
        <div
          v-if="status"
          class="text-medium-emphasis mt-1">
          {{ $t('replication.updated', {time: formatDate(lastUpdated)}) }}
        </div>
      </div>
      <v-spacer />
      <v-btn
        icon="mdi-refresh"
        variant="text"
        :loading="loading"
        @click="refreshAll">
        <v-tooltip activator="parent">{{ $t('replication.actions.refresh') }}</v-tooltip>
      </v-btn>
    </div>

    <v-alert
      v-if="!canManageReplication"
      type="error"
      variant="tonal"
      :title="$t('replication.forbidden')" />

    <template v-else>
      <section aria-labelledby="replication-health">
        <div class="d-flex align-center mb-3">
          <h2
            id="replication-health"
            class="text-h6">
            {{ $t('replication.health.title') }}
          </h2>
          <v-icon icon="mdi-information-outline" size="small" class="ml-2 text-medium-emphasis">
            <v-tooltip activator="parent">{{ $t('replication.health.help') }}</v-tooltip>
          </v-icon>
          <v-spacer />
          <v-chip
            v-if="status"
            size="small"
            variant="flat"
            :color="statusColor(status.health.status)">
            {{ status.health.status }}
          </v-chip>
        </div>
        <v-row>
          <v-col
            v-for="service in healthServices"
            :key="service.key"
            cols="12"
            sm="6"
            lg="3">
            <v-sheet
              border
              class="pa-4 fill-height"
              rounded="sm">
              <div class="d-flex align-center">
                <v-icon
                  :icon="service.icon"
                  class="mr-3"
                  :color="statusColor(service.value?.status)" />
                <div class="text-subtitle-1 font-weight-medium">{{ service.label }}</div>
                <v-spacer />
                <v-chip
                  size="x-small"
                  variant="tonal"
                  :color="statusColor(service.value?.status)">
                  {{ service.value?.status || $t('replication.health.unknown') }}
                </v-chip>
              </div>
              <div class="text-body-2 text-medium-emphasis mt-3">
                <span v-if="service.value?.duration_ms !== null && service.value?.duration_ms !== undefined">
                  {{ service.value.duration_ms }} ms
                </span>
                <span v-else>{{ service.value?.error || $t('replication.health.noResponse') }}</span>
              </div>
            </v-sheet>
          </v-col>
        </v-row>
      </section>

      <section
        class="mt-8"
        aria-labelledby="replication-backlog">
        <div class="d-flex align-center mb-3">
          <h2 id="replication-backlog" class="text-h6">{{ $t('replication.backlog.title') }}</h2>
          <v-icon icon="mdi-information-outline" size="small" class="ml-2 text-medium-emphasis">
            <v-tooltip activator="parent">{{ $t('replication.backlog.help') }}</v-tooltip>
          </v-icon>
        </div>
        <v-table
          density="comfortable"
          class="border-sm rounded-sm">
          <thead>
            <tr>
              <th>{{ $t('replication.columns.source') }}</th>
              <th class="text-end">{{ $t('replication.columns.total') }}</th>
              <th class="text-end">{{ $t('replication.columns.pending') }}</th>
              <th class="text-end">{{ $t('replication.columns.failed') }}</th>
              <th class="text-end">{{ $t('replication.columns.succeeded') }}</th>
              <th>{{ $t('replication.columns.nextAttempt') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="outbox in outboxSummaries"
              :key="outbox.key">
              <td>{{ outbox.label }}</td>
              <td class="text-end">{{ outbox.value?.total ?? '-' }}</td>
              <td class="text-end">{{ outbox.value?.pending ?? '-' }}</td>
              <td class="text-end">
                <v-chip
                  v-if="outbox.value"
                  size="x-small"
                  variant="tonal"
                  :color="outbox.value.failed > 0 ? 'error' : 'success'">
                  {{ outbox.value.failed }}
                </v-chip>
              </td>
              <td class="text-end">{{ outbox.value?.succeeded ?? '-' }}</td>
              <td>
                <span v-if="outbox.value?.available">{{ formatDate(outbox.value.next_attempt_at) }}</span>
                <span
                  v-else
                  class="text-error">{{ outbox.value?.error || $t('replication.health.unavailable') }}</span>
              </td>
            </tr>
          </tbody>
        </v-table>
      </section>

      <section
        class="mt-8"
        aria-labelledby="replication-add">
        <h2 id="replication-add" class="text-h6 mb-3">{{ $t('replication.add.title') }}</h2>
        <form @submit.prevent="addReplica">
          <v-row align="start">
            <v-col cols="12" md="4">
              <v-select
                v-model="replicaDatabaseId"
                :items="primaryDatabases"
                item-title="name"
                item-value="id"
                :label="$t('replication.add.database')"
                :no-data-text="$t('replication.add.empty')"
                :loading="loadingDatabases"
                :disabled="addingReplica"
                density="compact"
                variant="outlined"
                hide-details="auto" />
            </v-col>
            <v-col cols="12" md="3">
              <v-autocomplete
                v-model="replicaUrl"
                :items="transportSites"
                :label="$t('replication.add.target')"
                :error-messages="replicaUrlError"
                :disabled="addingReplica"
                density="compact"
                variant="outlined"
                hide-details="auto" />
            </v-col>
            <v-col cols="12" md="2">
              <v-select
                v-model="replicaTransport"
                :items="transportChoices(replicaUrl)"
                :label="$t('replication.transport.label')"
                :disabled="addingReplica"
                density="compact"
                variant="outlined"
                hide-details="auto" />
            </v-col>
            <v-col cols="12" md="3">
              <v-btn
                type="submit"
                color="primary"
                prepend-icon="mdi-database-plus"
                :disabled="!replicaDatabase || !(replicaUrl || '').trim() || !!replicaUrlError || loadingDatabases || addingReplica"
                :loading="addingReplica">
                {{ $t('replication.add.title') }}
              </v-btn>
            </v-col>
          </v-row>
        </form>
        <v-alert
          v-if="replicaQueued"
          class="mt-4"
          type="info"
          variant="tonal"
          closable
          @click:close="replicaQueued = null">
          {{ replicaQueued }}
        </v-alert>
      </section>

      <section class="mt-8" aria-labelledby="replication-transports">
        <h2 id="replication-transports" class="text-h6 mb-3">{{ $t('replication.transport.title') }}</h2>
        <v-data-table :headers="transportHeaders" :items="transportRows" :loading="loadingTransports" item-value="key">
          <template #item.transport="{item}">
            <v-select
              :model-value="transportDrafts[item.key] || item.transport"
              :items="transportChoices(item.site)"
              :aria-label="$t('replication.transport.label')"
              :disabled="savingTransport !== null"
              density="compact"
              variant="outlined"
              hide-details
              @update:model-value="transportDrafts[item.key] = $event" />
          </template>
          <template #item.actions="{item}">
            <v-btn
              icon="mdi-content-save"
              color="primary"
              variant="text"
              :aria-label="$t('replication.transport.save')"
              :loading="savingTransport === item.key"
              :disabled="savingTransport !== null || !transportDrafts[item.key] || transportDrafts[item.key] === item.transport"
              @click="saveTransport(item)">
              <v-tooltip activator="parent">{{ $t('replication.transport.save') }}</v-tooltip>
            </v-btn>
          </template>
        </v-data-table>
      </section>

      <section
        class="mt-8"
        aria-labelledby="replication-sync">
        <div class="d-flex align-center mb-3">
          <h2 id="replication-sync" class="text-h6">{{ $t('replication.synchronisation.title') }}</h2>
          <v-icon icon="mdi-information-outline" size="small" class="ml-2 text-medium-emphasis">
            <v-tooltip activator="parent">{{ $t('replication.synchronisation.help') }}</v-tooltip>
          </v-icon>
        </div>
        <v-row align="start">
          <v-col
            cols="12"
            md="5">
            <v-select
              v-model="selectedDatabaseId"
              :items="replicatedDatabases"
              item-title="name"
              item-value="id"
              :no-data-text="$t('replication.synchronisation.empty')"
              :label="$t('replication.synchronisation.database')"
              variant="outlined"
              hide-details="auto"
              :loading="loadingDatabases" />
          </v-col>
          <v-col
            cols="12"
            md="4">
            <v-select
              v-model="selectedTableId"
              :items="selectedDatabase?.tables || []"
              item-title="name"
              item-value="id"
              clearable
              :disabled="!selectedDatabaseId"
              :label="$t('replication.synchronisation.table')"
              variant="outlined"
              hide-details="auto" />
          </v-col>
          <v-col
            cols="12"
            md="3">
            <v-text-field
              v-model.number="pageSize"
              type="number"
              min="1"
              max="1000"
              :label="$t('replication.synchronisation.pageSize')"
              variant="outlined"
              hide-details="auto" />
          </v-col>
        </v-row>
        <div class="d-flex flex-wrap ga-2 mt-4">
          <v-btn
            color="primary"
            prepend-icon="mdi-database-sync"
            :disabled="!selectedDatabaseId || !validPageSize"
            :loading="synchronisingDatabase"
            @click="synchroniseDatabase">
            {{ $t('replication.actions.synchroniseDatabase') }}
          </v-btn>
          <v-btn
            variant="outlined"
            prepend-icon="mdi-table-sync"
            :disabled="!selectedDatabaseId || !selectedTableId || !validPageSize"
            :loading="synchronisingTable"
            @click="synchroniseTable">
            {{ $t('replication.actions.synchroniseTable') }}
          </v-btn>
        </div>
        <v-alert
          v-if="synchronisationResult"
          class="mt-4"
          type="success"
          variant="tonal"
          closable
          @click:close="synchronisationResult = null">
          {{ synchronisationResult }}
        </v-alert>
      </section>

      <section
        class="mt-8"
        aria-labelledby="replication-access">
        <div class="d-flex align-center mb-3">
          <h2
            id="replication-access"
            class="text-h6">
            {{ $t('replication.access.title') }}
          </h2>
          <v-icon icon="mdi-information-outline" size="small" class="ml-2 text-medium-emphasis">
            <v-tooltip activator="parent">{{ $t('replication.access.help') }}</v-tooltip>
          </v-icon>
          <v-spacer />
          <v-chip
            size="small"
            variant="tonal"
            :color="pendingAccessCount > 0 ? 'warning' : 'success'">
            {{ pendingAccessCount }}
            <v-tooltip activator="parent">{{ $t('replication.access.pendingCount', {count: pendingAccessCount}) }}</v-tooltip>
          </v-chip>
        </div>
        <v-alert
          v-if="replicaAccess.length === 0"
          type="info"
          variant="tonal"
          :text="$t('replication.access.empty')" />
        <v-data-table
          v-else
          :headers="accessHeaders"
          :items="replicaAccess"
          :loading="loadingAccess"
          item-value="database_id"
          density="comfortable">
          <template #item.origin="{item}">
            <div>{{ item.creation_location }}</div>
            <div class="text-caption text-medium-emphasis">
              {{ item.origin_owner?.username || $t('replication.access.legacy') }}
            </div>
          </template>
          <template #item.localUser="{item}">
            <v-select
              v-model="accessMappings[item.database_id]"
              :items="users"
              item-title="username"
              item-value="username"
              density="compact"
              variant="outlined"
              hide-details
              :label="$t('replication.access.localUser')" />
          </template>
          <template #item.status="{item}">
            <v-chip size="x-small" variant="tonal" :color="statusColor(item.status)">{{ item.status }}</v-chip>
          </template>
          <template #item.actions="{item}">
            <v-btn
              prepend-icon="mdi-account-check"
              color="primary"
              size="small"
              variant="tonal"
              :loading="mappingAccessId === item.database_id"
              :disabled="!accessMappings[item.database_id] || accessMappings[item.database_id] === item.local_username"
              @click="mapReplicationAccess(item)">
              {{ $t(item.local_username ? 'replication.actions.changeAccess' : 'replication.actions.assignAccess') }}
            </v-btn>
          </template>
        </v-data-table>
      </section>

      <section
        class="mt-8"
        aria-labelledby="replication-outboxes">
        <div class="d-flex align-center mb-2">
          <h2
            id="replication-outboxes"
            class="text-h6">
            {{ $t('replication.outboxes.title') }}
          </h2>
          <v-icon icon="mdi-information-outline" size="small" class="ml-2 text-medium-emphasis">
            <v-tooltip activator="parent">{{ $t('replication.outboxes.help') }}</v-tooltip>
          </v-icon>
          <v-spacer />
          <v-btn
            icon="mdi-refresh"
            variant="text"
            :aria-label="$t('replication.actions.refresh')"
            :loading="loadingOutboxes"
            @click="refreshOutbox">
            <v-tooltip activator="parent">{{ $t('replication.actions.refresh') }}</v-tooltip>
          </v-btn>
          <v-btn
            icon="mdi-replay"
            variant="text"
            :loading="retryingAll"
            :disabled="activeOutbox === 'data' && !selectedDatabaseId"
            @click="retryAll">
            <v-tooltip activator="parent">{{ $t('replication.actions.retryAll') }}</v-tooltip>
          </v-btn>
        </div>
        <v-tabs
          v-model="activeOutbox"
          color="primary">
          <v-tab value="replication">{{ $t('replication.sources.replication') }}</v-tab>
          <v-tab value="metadata">{{ $t('replication.sources.metadata') }}</v-tab>
          <v-tab value="data">{{ $t('replication.sources.data') }}</v-tab>
        </v-tabs>
        <v-window v-model="activeOutbox">
          <v-window-item value="replication">
            <v-data-table
              :headers="replicationHeaders"
              :items="replicationOutbox"
              :loading="loadingOutboxes"
              item-value="id"
              density="comfortable">
              <template #item.status="{item}">
                <v-chip size="x-small" variant="tonal" :color="statusColor(item.status)">{{ item.status }}</v-chip>
              </template>
              <template #item.nextAttemptAt="{item}">{{ formatDate(item.nextAttemptAt) }}</template>
              <template #item.actions="{item}">
                <v-btn
                  icon="mdi-replay"
                  size="small"
                  variant="text"
                  :disabled="item.status === 'CANCELLED' || cancellingEntryId !== null"
                  @click="retryEntry('replication', item.id)">
                  <v-tooltip activator="parent">{{ $t('replication.actions.retry') }}</v-tooltip>
                </v-btn>
                <v-btn
                  v-if="canCancelEntry(item)"
                  icon="mdi-cancel"
                  size="small"
                  variant="text"
                  color="error"
                  :aria-label="$t('replication.actions.cancel')"
                  :loading="cancellingEntryId === item.id"
                  :disabled="cancellingEntryId !== null"
                  @click="cancelEntry(item)">
                  <v-tooltip activator="parent">{{ $t('replication.actions.cancel') }}</v-tooltip>
                </v-btn>
              </template>
            </v-data-table>
          </v-window-item>
          <v-window-item value="metadata">
            <v-data-table
              :headers="metadataHeaders"
              :items="metadataOutbox"
              :loading="loadingOutboxes"
              item-value="id"
              density="comfortable">
              <template #item.status="{item}">
                <v-chip size="x-small" variant="tonal" :color="statusColor(item.status)">{{ item.status }}</v-chip>
              </template>
              <template #item.nextAttemptAt="{item}">{{ formatDate(item.nextAttemptAt) }}</template>
              <template #item.actions="{item}">
                <v-btn icon="mdi-replay" size="small" variant="text" @click="retryEntry('metadata', item.id)">
                  <v-tooltip activator="parent">{{ $t('replication.actions.retry') }}</v-tooltip>
                </v-btn>
              </template>
            </v-data-table>
          </v-window-item>
          <v-window-item value="data">
            <v-alert
              v-if="!selectedDatabaseId"
              class="mt-4"
              type="info"
              variant="tonal"
              :text="$t('replication.outboxes.selectDatabase')" />
            <v-data-table
              v-else
              :headers="dataHeaders"
              :items="dataOutbox"
              :loading="loadingOutboxes"
              item-value="id"
              density="comfortable">
              <template #item.status="{item}">
                <v-chip size="x-small" variant="tonal" :color="statusColor(item.status)">{{ item.status }}</v-chip>
              </template>
              <template #item.nextAttemptAt="{item}">{{ formatDate(item.nextAttemptAt) }}</template>
              <template #item.actions="{item}">
                <v-btn icon="mdi-replay" size="small" variant="text" @click="retryEntry('data', item.id)">
                  <v-tooltip activator="parent">{{ $t('replication.actions.retry') }}</v-tooltip>
                </v-btn>
              </template>
            </v-data-table>
          </v-window-item>
        </v-window>
      </section>
    </template>
  </div>
</template>

<script>
import { useCacheStore } from '@/stores/cache.js'
import { isSecondaryReplica } from '@/utils'

export default {
  data () {
    return {
      cacheStore: useCacheStore(),
      status: null,
      databases: [],
      replicaDatabaseId: null,
      replicaUrl: '',
      replicaTransport: 'REST',
      transportSites: [],
      rabbitmqSites: [],
      transportRoutes: [],
      transportDrafts: {},
      loadingTransports: false,
      savingTransport: null,
      addingReplica: false,
      replicaQueued: null,
      selectedDatabase: null,
      selectedDatabaseId: null,
      selectedTableId: null,
      pageSize: 100,
      replicationOutbox: [],
      metadataOutbox: [],
      dataOutbox: [],
      replicaAccess: [],
      users: [],
      accessMappings: {},
      mappingAccessId: null,
      activeOutbox: 'replication',
      synchronisationResult: null,
      loading: false,
      loadingDatabases: false,
      loadingOutboxes: false,
      outboxRequestId: 0,
      loadingAccess: false,
      synchronisingDatabase: false,
      synchronisingTable: false,
      retryingAll: false,
      cancellingEntryId: null,
      lastUpdated: null
    }
  },
  computed: {
    transportHeaders () {
      return [
        {title: this.$t('replication.columns.database'), key: 'databaseName'},
        {title: this.$t('replication.columns.target'), key: 'site'},
        {title: this.$t('replication.transport.label'), key: 'transport', sortable: false},
        {title: '', key: 'actions', sortable: false, align: 'end'}
      ]
    },
    transportRows () {
      return this.databases.flatMap(database => {
        const configured = this.transportRoutes.filter(route => route.databaseId === database.id)
        const sites = new Set([...Object.keys(database.replica_urls || {}), ...configured.map(route => route.site)]
          .map(site => this.normaliseSiteUrl(site)).filter(Boolean))
        return [...sites].map(site => ({
          key: `${database.id}:${site}`,
          databaseId: database.id,
          databaseName: database.name,
          site,
          transport: configured.find(route => this.normaliseSiteUrl(route.site) === site)?.transport || 'REST'
        }))
      })
    },
    roles () {
      return this.cacheStore.getRoles
    },
    canManageReplication () {
      return this.roles && this.roles.includes('system')
    },
    validPageSize () {
      return Number.isInteger(this.pageSize) && this.pageSize > 0 && this.pageSize <= 1000
    },
    primaryDatabases () {
      return this.databases.filter(database =>
        database.publication_state !== 'DRAFT' &&
        !isSecondaryReplica(database, this.$config.public.api.client)
      )
    },
    replicaDatabase () {
      return this.primaryDatabases.find(database => database.id === this.replicaDatabaseId)
    },
    replicaUrlError () {
      if (!(this.replicaUrl || '').trim()) {
        return ''
      }
      const target = this.normaliseSiteUrl(this.replicaUrl)
      if (!target) {
        return this.$t('replication.add.invalidUrl')
      }
      if ([this.$config.public.api.client, this.replicaDatabase?.creation_location]
        .some(url => this.normaliseSiteUrl(url) === target)) {
        return this.$t('replication.add.sameSite')
      }
      if (Object.keys(this.replicaDatabase?.replica_urls || {})
        .some(url => this.normaliseSiteUrl(url) === target)) {
        return this.$t('replication.add.exists')
      }
      return ''
    },
    replicatedDatabases () {
      return this.primaryDatabases.filter(database =>
        database.replica_urls && Object.keys(database.replica_urls).length > 0
      )
    },
    pendingAccessCount () {
      return this.replicaAccess.filter(access => access.status === 'PENDING').length
    },
    healthServices () {
      return [
        {key: 'replication', label: this.$t('replication.sources.replication'), icon: 'mdi-database-sync', value: this.status?.health?.replication_service},
        {key: 'metadata', label: this.$t('replication.sources.metadata'), icon: 'mdi-database-cog', value: this.status?.health?.metadata_service},
        {key: 'data', label: this.$t('replication.sources.data'), icon: 'mdi-database', value: this.status?.health?.data_service},
        {key: 'broker', label: this.$t('replication.sources.broker'), icon: 'mdi-message-processing', value: this.status?.health?.broker}
      ]
    },
    outboxSummaries () {
      return [
        {key: 'replication', label: this.$t('replication.sources.replication'), value: this.status?.outboxes?.replication_service},
        {key: 'metadata', label: this.$t('replication.sources.metadata'), value: this.status?.outboxes?.metadata_service},
        {key: 'data', label: this.$t('replication.sources.data'), value: this.status?.outboxes?.data_service}
      ]
    },
    replicationHeaders () {
      return [
        {title: this.$t('replication.columns.operation'), key: 'operationType'},
        {title: this.$t('replication.columns.target'), key: 'targetSiteUrl'},
        {title: this.$t('replication.columns.status'), key: 'status'},
        {title: this.$t('replication.columns.attempts'), key: 'attempts'},
        {title: this.$t('replication.columns.nextAttempt'), key: 'nextAttemptAt'},
        {title: '', key: 'actions', sortable: false, align: 'end'}
      ]
    },
    metadataHeaders () {
      return [
        {title: this.$t('replication.columns.operation'), key: 'notificationType'},
        {title: this.$t('replication.columns.path'), key: 'path'},
        {title: this.$t('replication.columns.status'), key: 'status'},
        {title: this.$t('replication.columns.attempts'), key: 'attempts'},
        {title: this.$t('replication.columns.nextAttempt'), key: 'nextAttemptAt'},
        {title: '', key: 'actions', sortable: false, align: 'end'}
      ]
    },
    dataHeaders () {
      return [
        {title: this.$t('replication.columns.method'), key: 'httpMethod'},
        {title: this.$t('replication.columns.table'), key: 'tableId'},
        {title: this.$t('replication.columns.status'), key: 'status'},
        {title: this.$t('replication.columns.attempts'), key: 'attempts'},
        {title: this.$t('replication.columns.nextAttempt'), key: 'nextAttemptAt'},
        {title: '', key: 'actions', sortable: false, align: 'end'}
      ]
    },
    accessHeaders () {
      return [
        {title: this.$t('replication.columns.database'), key: 'database_name'},
        {title: this.$t('replication.columns.origin'), key: 'origin'},
        {title: this.$t('replication.columns.localUser'), key: 'localUser', sortable: false},
        {title: this.$t('replication.columns.status'), key: 'status'},
        {title: '', key: 'actions', sortable: false, align: 'end'}
      ]
    }
  },
  watch: {
    replicaUrl () {
      this.replicaTransport = 'REST'
    },
    activeOutbox () {
      this.refreshOutbox()
    },
    selectedDatabaseId (databaseId) {
      this.selectedTableId = null
      this.selectedDatabase = null
      this.synchronisationResult = null
      this.dataOutbox = []
      if (this.activeOutbox === 'data') {
        this.refreshOutbox()
      }
      if (!databaseId) {
        return
      }
      const databaseService = useDatabaseService()
      databaseService.findOne(databaseId)
        .then(database => {
          if (this.selectedDatabaseId === databaseId) {
            this.selectedDatabase = database
          }
        })
        .catch(error => {
          if (this.selectedDatabaseId === databaseId) this.showError(error)
        })
    }
  },
  mounted () {
    if (this.canManageReplication) {
      this.refreshAll()
    }
  },
  methods: {
    transportChoices (site) {
      return [
        {title: 'REST', value: 'REST'},
        {title: 'RabbitMQ', value: 'RABBITMQ', props: {disabled: !this.rabbitmqSites.includes(this.normaliseSiteUrl(site || ''))}}
      ]
    },
    async loadTransports () {
      this.loadingTransports = true
      try {
        const config = await useReplicationService().findTransports()
        this.transportRoutes = config.routes
        this.transportSites = config.sites
        this.rabbitmqSites = config.rabbitmqSites
      } catch (error) {
        this.showError(error)
      } finally {
        this.loadingTransports = false
      }
    },
    async saveTransport (item) {
      if (!this.canManageReplication || this.savingTransport !== null || !this.transportDrafts[item.key]) return
      if (!confirm(this.$t('replication.transport.confirm', {site: item.site}))) return
      this.savingTransport = item.key
      try {
        await useReplicationService().saveTransport(item.databaseId, item.site, this.transportDrafts[item.key])
        delete this.transportDrafts[item.key]
        await this.loadTransports()
        useToastInstance().success(this.$t('replication.transport.saved'))
      } catch (error) {
        this.showError(error)
      } finally {
        this.savingTransport = null
      }
    },
    normaliseSiteUrl (value) {
      try {
        const url = new URL(value.trim())
        if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
          return null
        }
        return url.href.replace(/\/+$/, '')
      } catch {
        return null
      }
    },
    async addReplica () {
      if (!this.canManageReplication || !this.replicaDatabase || !(this.replicaUrl || '').trim() ||
        this.replicaUrlError || this.addingReplica || this.loadingDatabases) {
        return
      }
      const database = this.replicaDatabase
      const url = this.normaliseSiteUrl(this.replicaUrl)
      this.addingReplica = true
      this.replicaQueued = null
      try {
        await useReplicationService().addReplica(database.id, url, this.replicaTransport)
        this.replicaQueued = this.$t('replication.add.queued', {database: database.name, url})
        useToastInstance().success(this.replicaQueued)
        this.replicaUrl = ''
        await this.refreshAll()
      } catch (error) {
        this.showError(error)
      } finally {
        this.addingReplica = false
      }
    },
    statusColor (status) {
      if (['UP', 'SUCCEEDED', 'COMPLETED'].includes(status)) {
        return 'success'
      }
      if (['DOWN', 'FAILED'].includes(status)) {
        return 'error'
      }
      if (['DEGRADED', 'PENDING', 'PROCESSING'].includes(status)) {
        return 'warning'
      }
      return 'secondary'
    },
    formatDate (value) {
      if (!value) {
        return '-'
      }
      return new Intl.DateTimeFormat(undefined, {dateStyle: 'medium', timeStyle: 'medium'}).format(new Date(value))
    },
    showError (error) {
      const toast = useToastInstance()
      toast.error(error?.message || this.$t('replication.error'))
    },
    async refreshAll () {
      if (!this.canManageReplication || this.loading) {
        return
      }
      this.loading = true
      try {
        await Promise.all([
          this.loadStatus(),
          this.loadTransports(),
          this.loadDatabases(),
          this.loadAccess(),
          this.refreshOutbox()
        ])
      } finally {
        this.loading = false
      }
    },
    async loadStatus () {
      try {
        this.status = await useReplicationService().findStatus()
        this.lastUpdated = new Date()
      } catch (error) {
        this.showError(error)
      }
    },
    async loadDatabases () {
      this.loadingDatabases = true
      try {
        this.databases = await useDatabaseService().findAll()
      } catch (error) {
        this.showError(error)
      } finally {
        this.loadingDatabases = false
      }
    },
    async loadAccess () {
      this.loadingAccess = true
      try {
        const [replicaAccess, users] = await Promise.all([
          useReplicationService().findAccess(),
          useUserService().findAll()
        ])
        this.replicaAccess = replicaAccess
        this.users = users
        this.accessMappings = Object.fromEntries(
          replicaAccess.map(access => [access.database_id, access.local_username])
        )
      } catch (error) {
        this.showError(error)
      } finally {
        this.loadingAccess = false
      }
    },
    async refreshOutbox () {
      if (!this.canManageReplication) {
        return
      }
      const requestId = ++this.outboxRequestId
      const source = this.activeOutbox
      const databaseId = this.selectedDatabaseId
      const service = useReplicationService()
      this.loadingOutboxes = true
      try {
        const entries = source === 'replication'
          ? await service.findReplicationOutbox()
          : source === 'metadata'
            ? await service.findMetadataOutbox()
            : databaseId ? await service.findDataOutbox(databaseId) : []
        if (requestId === this.outboxRequestId && source === this.activeOutbox &&
          (source !== 'data' || databaseId === this.selectedDatabaseId)) {
          this[`${source}Outbox`] = entries
        }
      } catch (error) {
        if (requestId === this.outboxRequestId) this.showError(error)
      } finally {
        if (requestId === this.outboxRequestId) this.loadingOutboxes = false
      }
    },
    async synchroniseDatabase () {
      this.synchronisingDatabase = true
      try {
        const result = await useReplicationService().synchroniseDatabase(this.selectedDatabaseId, this.pageSize)
        this.synchronisationResult = this.$t('replication.synchronisation.databaseResult', { tables: result.tables, jobs: result.jobs.length })
        await this.refreshAll()
      } catch (error) {
        this.showError(error)
      } finally {
        this.synchronisingDatabase = false
      }
    },
    async synchroniseTable () {
      this.synchronisingTable = true
      try {
        const result = await useReplicationService().synchroniseTable(
          this.selectedDatabaseId,
          this.selectedTableId,
          this.pageSize
        )
        this.synchronisationResult = this.$t('replication.synchronisation.tableResult', { jobs: result.jobs.length })
        await this.refreshAll()
      } catch (error) {
        this.showError(error)
      } finally {
        this.synchronisingTable = false
      }
    },
    async retryAll () {
      this.retryingAll = true
      const service = useReplicationService()
      try {
        if (this.activeOutbox === 'replication') {
          await service.retryReplicationOutbox()
        } else if (this.activeOutbox === 'metadata') {
          await service.retryMetadataOutbox()
        } else {
          await service.retryDataOutbox(this.selectedDatabaseId)
        }
        useToastInstance().success(this.$t('replication.retryQueued'))
        await Promise.all([this.refreshOutbox(), this.loadStatus()])
      } catch (error) {
        this.showError(error)
      } finally {
        this.retryingAll = false
      }
    },
    async retryEntry (source, id) {
      const service = useReplicationService()
      try {
        const result = source === 'replication'
          ? await service.retryReplicationOutboxEntry(id)
          : source === 'metadata'
            ? await service.retryMetadataOutboxEntry(id)
            : await service.retryDataOutboxEntry(this.selectedDatabaseId, id)
        if (result?.retried === true) {
          useToastInstance().success(this.$t('replication.retryQueued'))
        }
        await Promise.all([this.refreshOutbox(), this.loadStatus()])
      } catch (error) {
        this.showError(error)
      }
    },
    canCancelEntry (item) {
      return this.canManageReplication && ['PENDING', 'FAILED'].includes(item.status)
    },
    async cancelEntry (item) {
      if (!this.canCancelEntry(item) || this.cancellingEntryId !== null ||
        !confirm(this.$t('replication.outboxes.cancelConfirm', {
          id: item.id, operation: item.operationType, target: item.targetSiteUrl
        }))) {
        return
      }
      this.cancellingEntryId = item.id
      try {
        await useReplicationService().cancelReplicationOutboxEntry(item.id, this.$t('replication.outboxes.cancelReason'))
        item.status = 'CANCELLED'
        item.nextAttemptAt = null
        useToastInstance().success(this.$t('replication.outboxes.cancelled'))
        await Promise.all([this.refreshOutbox(), this.loadStatus()])
      } catch (error) {
        this.showError(error)
      } finally {
        this.cancellingEntryId = null
      }
    },
    async mapReplicationAccess (item) {
      const localUsername = this.accessMappings[item.database_id]
      if (!localUsername) {
        return
      }
      this.mappingAccessId = item.database_id
      try {
        await useReplicationService().mapAccess(item.database_id, localUsername)
        useToastInstance().success(this.$t('replication.access.mapped', {username: localUsername}))
        await this.refreshAll()
      } catch (error) {
        this.showError(error)
      } finally {
        this.mappingAccessId = null
      }
    }
  }
}
</script>

<style scoped>
.replication-page {
  max-width: 1440px;
  margin: 0 auto;
  padding-bottom: 48px;
}

:deep(.v-data-table) {
  border: 1px solid rgba(var(--v-border-color), var(--v-border-opacity));
}

:deep(.v-data-table td) {
  max-width: 320px;
  overflow-wrap: anywhere;
}
</style>
