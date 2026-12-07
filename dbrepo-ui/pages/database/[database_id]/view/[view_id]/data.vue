<template>
  <IdentifierSummary
    v-if="unavailableCitation"
    :identifier="unavailableCitation" />
  <div
    v-else-if="canReadData">
    <ViewToolbar
      v-if="view" />
    <v-toolbar
      color="secondary"
      :title="$t('toolbars.database.current')"
      flat>
      <v-btn
        :prepend-icon="$vuetify.display.mdAndUp ? 'mdi-download' : null"
        variant="flat"
        :loading="downloadLoading"
        :text="$t('toolbars.table.data.download')"
        class="mr-2"
        @click.stop="download" />
      <v-btn
        :prepend-icon="$vuetify.display.mdAndUp ? 'mdi-refresh' : null"
        variant="flat"
        :text="$t('toolbars.table.data.refresh')"
        class="mr-2"
        :loading="loadingData"
        @click="reload" />
    </v-toolbar>
    <v-card
      rounded="0"
      variant="flat">
      <QueryResults
        id="query-results"
        ref="queryResults"
        type="view"
        class="mt-0 mb-0" />
    </v-card>
    <v-breadcrumbs :items="items" class="pa-0 mt-2" />
  </div>
</template>

<script>
import QueryResults from '@/components/subset/Results.vue'

export default {
  components: {
    QueryResults
  },
  data () {
    return {
      loadingData: false,
      downloadLoading: false,
      items: [
        {
          title: this.$t('navigation.databases'),
          to: '/database'},
        {
          title: `${this.$route.params.database_id}`,
          to: `/database/${this.$route.params.database_id}`
        },
        {
          title: this.$t('navigation.views'),
          to: `/database/${this.$route.params.database_id}/view`
        },
        {
          title: `${this.$route.params.view_id}`,
          to: `/database/${this.$route.params.database_id}/view/${this.$route.params.view_id}`
        },
        {
          title: this.$t('navigation.data'),
          to: `/database/${this.$route.params.database_id}/view/${this.$route.params.view_id}/data`,
          disabled: true
        }
      ],
      cacheStore: useCacheStore()
    }
  },
  computed: {
    unavailableCitation () {
      return this.view?.identifiers?.find(identifier => identifier.data_unavailable_at)
    },
    database () {
      return this.cacheStore.getDatabase
    },
    view () {
      return this.cacheStore.getView
    },
    access () {
      return this.cacheStore.getAccess
    },
    cacheUser () {
      return this.cacheStore.getUser
    },
    canReadData () {
      if (this.unavailableCitation || !this.view) {
        return false
      }
      if (this.cacheStore.isSystemUser || this.view.is_public) {
        return true
      }
      if (!this.access) {
        return false
      }
      const userService = useUserService()
      return userService.hasReadAccess(this.access)
    },
  },
  watch: {
    canReadData: {
      flush: 'post',
      handler (canRead) {
        if (canRead) {
          this.reload()
        }
      }
    }
  },
  mounted () {
    if (!this.canReadData) {
      return
    }
    this.reload()
  },
  methods: {
    reload () {
      this.$refs.queryResults.reExecute(this.$route.params.view_id)
      this.$refs.queryResults.reExecuteCount(this.$route.params.view_id)
    },
    download () {
      this.downloadLoading = true
      const viewService = useViewService()
      viewService.exportData(this.$route.params.database_id, this.$route.params.view_id)
        .then((data) => {
          this.downloadLoading = false
          const url = URL.createObjectURL(data)
          const link = document.createElement('a')
          link.href = url
          link.download = 'view.csv'
          document.body.appendChild(link)
          link.click()
        })
        .catch(({code, message}) => {
          this.downloadLoading = false
          const toast = useToastInstance()
          if (typeof code !== 'string') {
            toast.error(message)
            return
          }
          toast.error(this.$t(code))
        })
        .finally(() => {
          this.downloadLoading = false
        })
    }
  }
}
</script>
