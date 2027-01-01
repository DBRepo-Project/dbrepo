<template>
  <Summary
    v-if="identifier?.data_unavailable_at"
    :identifier="identifier" />
  <div
    v-else-if="canViewInfo">
    <DatabaseToolbar />
    <v-alert v-if="database?.publication_state === 'DRAFT'" variant="tonal" type="info">
      {{ $t('publication.draft') }}
    </v-alert>
    <v-card v-else-if="database?.record_url" variant="flat">
      <v-card-text>
        <strong>{{ $t('publication.evolving') }}</strong>
        <p><a :href="database.record_url">{{ database.record_url }}</a></p>
        {{ $t('publication.scope') }}
      </v-card-text>
    </v-card>
    <v-window
      v-model="tab">
      <v-window-item value="1">
        <span
          v-if="viewIdentifiers">
          <Summary
            v-if="identifier"
            :identifier="identifier" />
          <v-card
            variant="flat"
            rounded="0">
            <v-card-text>
              <Select
                :identifiers="database?.identifiers"
                :identifier="identifier" />
            </v-card-text>
          </v-card>
          <v-divider />
        </span>
        <v-card
          v-if="canViewInfo"
          :title="$t('pages.database.title')"
          variant="flat"
          rounded="0">
          <v-card-text>
            <v-skeleton-loader
              v-if="!database"
              type="list-item-three-line"
              width="50%" />
            <v-list
              v-if="database"
              lines="two"
              dense>
              <v-list-item
                v-if="previewImage"
                :title="$t('pages.database.image.title')"
                density="compact">
                <a
                  :href="previewImage">
                  <v-img
                    :src="previewImage"
                    :alt="$t('pages.database.image.alt')"
                    :title="$t('pages.database.image.alt')"
                    :max-width="maxWidth"
                    :max-height="maxHeight" />
                </a>
              </v-list-item>
              <v-list-item
                v-if="canViewDashboard"
                :title="$t('pages.database.dashboard.title')"
                density="compact">
                <NuxtLink
                  :href="`${config.public.dashboard.url}/d/${database.dashboard_uid}${cacheUser ? '?forceLogin=true' : ''}`">
                  {{ $t('pages.database.dashboard.text') }}
                </NuxtLink>
              </v-list-item>
              <v-list-item
                :title="$t('pages.database.id.title')"
                density="compact">
                <div>
                  {{ database.id }}
                </div>
              </v-list-item>
              <v-list-item
                :title="$t('pages.database.name.title')"
                density="compact">
                <div>
                  {{ database.name }}
                </div>
              </v-list-item>
              <v-list-item
                :title="$t('pages.database.internal-name.title')"
                density="compact">
                <div>
                  {{ database.internal_name }}
                </div>
              </v-list-item>
              <v-list-item
                v-if="databaseSize"
                :title="$t('pages.database.size.title')"
                density="compact">
                <div>
                  {{ databaseSize }}
                </div>
              </v-list-item>
              <v-list-item
                v-if="access && access.type"
                :title="$t('pages.database.subpages.access.title')"
                density="compact">
                <div v-if="access && access.type">
                  <span>
                    <v-badge
                      v-if="databaseExtraInfo"
                      inline
                      :content="databaseExtraInfo"
                      color="secondary">
                      <span>
                        {{ accessDescription.text }}
                      </span>
                    </v-badge>
                    <span
                      v-else>
                      {{ accessDescription.text }}
                    </span>
                  </span>
                </div>
              </v-list-item>
              <v-list-item
                :title="$t('pages.database.owner.title')"
                density="compact">
                <div>
                  <UserBadge
                    :user="database.owner"
                    :other-user="cacheUser" />
                </div>
              </v-list-item>
              <v-list-item
                v-if="database.contact"
                :title="$t('pages.database.contact.title')"
                density="compact">
                <div>
                  <UserBadge
                    :user="database.contact"
                    :other-user="cacheUser" />
                </div>
              </v-list-item>
              <v-list-item
                v-if="database.created"
                :title="$t('pages.database.creation.title')">
                {{ formatUTC(database.created) }}
              </v-list-item>
            </v-list>
          </v-card-text>
        </v-card>
        <v-divider />
        <v-card
          :title="$t('pages.container.title')"
          variant="flat"
          rounded="0">
          <v-card-text>
            <v-skeleton-loader
              v-if="!database"
              type="list-item-three-line"
              width="50%" />
            <v-list
              v-if="database"
              lines="two"
              dense>
              <v-list-item
                :title="$t('pages.container.name.title')"
                density="compact">
                <div>
                  {{ container_name }}
                </div>
              </v-list-item>
              <v-list-item
                :title="$t('pages.container.internal-name.title')"
                density="compact">
                <div>
                  {{ container_internal_name }}
                </div>
              </v-list-item>
              <v-list-item
                :title="$t('pages.container.image-name.title')"
                density="compact">
                <div>
                  {{ image_name }}
                </div>
              </v-list-item>
              <v-list-item
                :title="$t('pages.container.image-tag.title')"
                density="compact">
                <div>
                  {{ image_version }}
                </div>
              </v-list-item>
            </v-list>
          </v-card-text>
        </v-card>
      </v-window-item>
    </v-window>
    <v-breadcrumbs
      :items="items"
      class="pa-0 mt-2" />
  </div>
</template>

<script setup>
import { ref } from 'vue'

const config = useRuntimeConfig()
const { pid } = useRoute().query
const { database_id } = useRoute().params
const { data } = await useFetch(`${config.public.api.client}/api/v1/identifier?dbid=${database_id}&type=database&status=published`)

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
import DatabaseToolbar from '@/components/database/DatabaseToolbar.vue'
import Summary from '@/components/identifier/Summary.vue'
import Select from '@/components/identifier/Select.vue'
import UserBadge from '@/components/user/UserBadge.vue'
import { formatTimestampUTCLabel, isSecondaryReplica, sizeToHumanLabel } from '@/utils'
import { useCacheStore } from '@/stores/cache.js'

export default {
  components: {
    DatabaseToolbar,
    Summary,
    Select,
    UserBadge
  },
  data () {
    return {
      error: null,
      items: [
        {
          title: this.$t('navigation.databases'),
          to: '/database'
        },
        {
          title: `${this.$route.params.database_id}`,
          to: `/database/${this.$route.params.database_id}/info`
        },
        {
          title: this.$t('navigation.info'),
          to: `/database/${this.$route.params.database_id}/info`,
          disabled: true
        }
      ],
      cacheStore: useCacheStore()
    }
  },
  computed: {
    tab () {
      return 0
    },
    buttonVariant () {
      const runtimeConfig = useRuntimeConfig()
      return this.$vuetify.theme.global.name.toLowerCase().endsWith('contrast') ? runtimeConfig.public.variant.button.contrast : runtimeConfig.public.variant.button.normal
    },
    description () {
      if (!this.identifier) {
        return ''
      }
      return this.database.identifier.description
    },
    maxWidth () {
      return this.$config.public.database.image.width
    },
    maxHeight () {
      return this.$config.public.database.image.height
    },
    publisher () {
      if (!this.identifier) {
        return ''
      }
      return this.database.identifier.publisher
    },
    database () {
      return this.cacheStore.getDatabase
    },
    cacheUser () {
      return this.cacheStore.getUser
    },
    access () {
      return this.cacheStore.getAccess
    },
    pid () {
      return this.$route.query.pid
    },
    internal_name () {
      if (!this.database) {
        return
      }
      return this.database.internal_name
    },
    container_name () {
      if (!this.database) {
        return
      }
      return this.database.container.name
    },
    container_internal_name () {
      if (!this.database) {
        return
      }
      return this.database.container.internal_name
    },
    image_name () {
      if (!this.database) {
        return
      }
      return this.database.container.image.name
    },
    image_version () {
      if (!this.database) {
        return
      }
      return this.database.container.image.version
    },
    contact () {
      const databaseService = useDatabaseService()
      return databaseService.databaseToContact(this.database)
    },
    owner () {
      const databaseService = useDatabaseService()
      return databaseService.databaseToOwner(this.database)
    },
    accessDescription () {
      if (!this.access) {
        return
      }
      if (isSecondaryReplica(this.database, this.$config.public.api.client)) {
        return { text: this.$t('pages.database.subpages.access.read') }
      }
      switch (this.access.type) {
        case 'read':
          return { text: this.$t('pages.database.subpages.access.read') }
        case 'write_own':
          return { text: this.$t('pages.database.subpages.access.write-own') }
        case 'write_all':
          return { text: this.$t('pages.database.subpages.access.write-all') }
        default:
          return { text: null, class: null }
      }
    },
    databaseExtraInfo () {
      return this.$config.public.database.extra
    },
    viewIdentifiers () {
      if (!this.database) {
        return false
      }
      if (this.database.identifiers.filter(i => i.status === 'published').length > 0) {
        return true
      }
      if (!this.cacheUser) {
        return false
      }
      return this.database.identifiers.filter(i => i.owner.username === this.cacheUser.preferred_username).length > 0
    },
    databaseSize () {
      if (!this.database) {
        return null
      }
      let sum = 0
      this.database.tables.forEach((t) => { sum += t.data_length })
      return sizeToHumanLabel(sum)
    },
    previewImage () {
      if (!this.database) {
        return null
      }
      return this.database.preview_image
    },
    canViewInfo () {
      if (!this.database) {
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
    canViewDashboard () {
      if (!this.database || !this.database.views) {
        return false
      }
      if (!this.database.is_public && !this.database.is_schema_public) {
        return false
      }
      return this.database.dashboard_uid
    }
  },
  methods: {
    formatUTC (timestamp) {
      return formatTimestampUTCLabel(timestamp)
    }
  }
}
</script>
