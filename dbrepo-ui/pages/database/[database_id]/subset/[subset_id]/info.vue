<template>
  <Summary
    v-if="identifier?.data_unavailable_at"
    :identifier="identifier" />
  <div
    v-else-if="identifier || canViewInfo">
    <SubsetToolbar />
    <v-card
      variant="flat"
      rounded="0">
      <Summary
        v-if="identifier"
        :identifier="identifier" />
      <v-card-text
        v-if="identifier">
        <Select
          :identifiers="identifiers"
          :identifier="identifier" />
      </v-card-text>
    </v-card>
    <v-divider
      v-if="canViewInfo && identifier" />
    <v-card
      v-if="canViewInfo"
      variant="flat"
      rounded="0"
      :title="$t('pages.subset.title')">
      <v-card-text>
        <v-list
          lines="two"
          dense>
          <v-list-item
            :title="$t('pages.subset.id.title')">
            {{ subset.id }}
          </v-list-item>
          <v-list-item
            :title="$t('pages.subset.origin.title')"
            density="compact">
            <a v-if="originUrl" :href="originUrl" target="_blank" rel="noopener noreferrer">{{ originUrl }}</a>
            <span v-else>{{ $t('pages.subset.origin.unavailable') }}</span>
          </v-list-item>
          <v-list-item
            v-if="database"
            :title="$t('pages.subset.visibility.title')"
            density="compact">
            <ResourceStatus
              v-if="!identifier"
              :inline="true"
              :resource="database" />
            <ResourceStatus
              v-else
              :inline="true"
              :resource="identifier" />
          </v-list-item>
          <v-list-item
            v-if="subset.owner"
            :title="$t('pages.subset.creator.title')"
            density="compact">
            <UserBadge
              :user="subset.owner"
              :other-user="cacheUser" />
          </v-list-item>
          <v-list-item
            :title="$t('pages.subset.query.title')"
            density="compact">
            <pre
              class="line-break">{{ subset.query }}</pre>
          </v-list-item>
          <v-list-item
            :title="$t('pages.subset.query.normalized.title')"
            density="compact">
            <pre
              class="line-break">{{ subset.query_normalized }}</pre>
          </v-list-item>
          <v-list-item
            :title="`${$t('pages.subset.query.title')} ${$t('pages.subset.hash.title')}`"
            density="compact">
            <pre>{{ $t('pages.subset.hash.prefix') }}:{{ subset.query_hash }}</pre>
          </v-list-item>
          <v-list-item
            v-if="executionUTC"
            :title="$t('pages.subset.executed.title')"
            density="compact">
            {{ executionUTC }}
          </v-list-item>
          <v-list-item
            :title="`${$t('pages.subset.result.title')} ${$t('pages.subset.hash.title')}`"
            density="compact">
            <pre v-if="subset.result_hash">{{ $t('pages.subset.hash.prefix') }}:{{ subset.result_hash }}</pre>
            <span v-else>(none)</span>
          </v-list-item>
          <v-list-item
            :title="$t('pages.subset.rows.title')"
            density="compact">
            {{ subset.result_number }}
          </v-list-item>
        </v-list>
      </v-card-text>
    </v-card>
    <v-breadcrumbs :items="items" class="pa-0 mt-2" />
  </div>
</template>

<script setup>
import { ref } from 'vue'

const config = useRuntimeConfig()
const { pid } = useRoute().query
const { database_id, subset_id } = useRoute().params
const { data } = await useFetch(`${config.public.api.client}/api/v1/identifier?dbid=${database_id}&qid=${subset_id}&type=subset&status=published`)

const identifier = ref(data.value?.find(record => record.id === pid) ?? data.value?.[0] ?? null)
if (identifier.value) {
  const identifierService = useIdentifierService()
  useServerHead(identifierService.identifiersToServerHead(data.value, identifier.value))
  useServerSeoMeta(identifierService.identifiersToServerSeoMeta([identifier.value]))
}

const cacheStore = useCacheStore()
cacheStore.setIdentifier(identifier)
</script>
<script>
import Summary from '@/components/identifier/Summary.vue'
import SubsetToolbar from '@/components/subset/SubsetToolbar.vue'
import Select from '@/components/identifier/Select.vue'
import UserBadge from '@/components/user/UserBadge.vue'
import { formatTimestampUTCLabel } from '@/utils'
import { useCacheStore } from '@/stores/cache.js'

export default {
  components: {
    Select,
    Summary,
    SubsetToolbar,
    UserBadge
  },
  data () {
    return {
      items: [
        {
          title: this.$t('navigation.databases'),
          to: '/database'
        },
        {
          title: `${this.$route.params.database_id}`,
          to: `/database/${this.$route.params.database_id}`
        },
        {
         title: this.$t('navigation.subsets'),
          to: `/database/${this.$route.params.database_id}/subset`
        },
        {
          title: `${this.$route.params.subset_id}`,
          to: `/database/${this.$route.params.database_id}/subset/${this.$route.params.subset_id}/info`
        },
        {
          title: this.$t('navigation.info'),
          to: `/database/${this.$route.params.database_id}/subset/${this.$route.params.subset_id}/info`,
          disabled: true
        }
      ],
      persistQueryExists: false,
      persistQueryDialog: false,
      loadingDatabase: false,
      loadingIdentifier: false,
      downloadLoading: false,
      error: false,
      promises: [],
      cacheStore: useCacheStore()
    }
  },
  computed: {
    originUrl () {
      try {
        const url = new URL(this.subset?.creation_location)
        return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : null
      } catch {
        return null
      }
    },
    pid () {
      return this.$route.query.pid
    },
    database () {
      return this.cacheStore.getDatabase
    },
    cacheUser () {
      return this.cacheStore.getUser
    },
    subset () {
      return this.cacheStore.getSubset
    },
    access () {
      return this.cacheStore.getAccess
    },
    identifiers () {
      if (!this.database || !this.database.subsets) {
        return []
      }
      return this.database.subsets.filter(i => i.query_id === this.$route.params.subset_id)
    },
    canViewInfo () {
      if (!this.database || !this.subset) {
        return false
      }
      if (this.cacheStore.isSystemUser || this.database.is_public || this.database.is_schema_public) {
        return true
      }
      if (!this.access) {
        return false
      }
      const userService = useUserService()
      return userService.hasReadAccess(this.access)
    },
    title () {
      if (!this.identifier) {
        return null
      }
      const enTitle = this.identifier.titles.filter(t => t.language).filter(t => t.language === 'en')
      if (enTitle.length !== 1) {
        return this.identifier.titles[0].title
      }
      return enTitle[0].title
    },
    publisher () {
      if (this.database.publisher === null) {
        return 'NA'
      }
      return this.database.publisher
    },
    executionUTC () {
      if (!this.subset) {
        return null
      }
      return formatTimestampUTCLabel(this.subset.execution)
    }
  }
}
</script>
