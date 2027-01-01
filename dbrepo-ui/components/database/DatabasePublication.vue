<template>
  <v-card variant="flat" :title="$t('publication.title')">
    <v-card-text>
      <p>{{ $t('publication.ready') }} · {{ doi || $t('publication.noDoi') }}</p>
      <template v-if="published">
        <p class="mt-2">{{ $t('publication.published') }} {{ published.first_published_at }}</p>
        <a :href="published.record_url">{{ published.record_url }}</a>
        <p>{{ $t('publication.scope') }}</p>
      </template>
      <template v-else-if="database.publication_state === 'DRAFT'">
        <p class="my-3">{{ $t('publication.draft') }}</p>
        <v-form v-if="primary" @submit.prevent="publish">
          <v-alert variant="tonal" type="info" class="mb-4">{{ $t('publication.public') }}</v-alert>
          <v-text-field
            v-for="field in fields"
            :key="field"
            v-model.trim="metadata[field]"
            :label="$t('publication.' + (field === 'title' ? 'name' : field))"
            :disabled="busy"
            maxlength="255"
            required />
          <v-checkbox v-model="confirmed" :label="$t('publication.confirm')" :disabled="busy" />
          <v-alert v-if="failed" class="mb-3" type="error">{{ $t('publication.failed') }}</v-alert>
          <v-btn :disabled="!valid" :loading="busy" type="submit" color="primary">
            {{ $t('publication.action') }}
          </v-btn>
        </v-form>
      </template>
      <p v-else>{{ $t('publication.legacy') }}</p>
    </v-card-text>
  </v-card>
</template>

<script setup lang="ts">
const props = defineProps<{ database: DatabaseDto, primary: boolean }>()
const emit = defineEmits(['published'])
const fields = ['title', 'creator', 'publisher'] as const
const metadata = reactive({ title: props.database.name, creator: '', publisher: '' })
const confirmed = ref(false)
const busy = ref(false)
const failed = ref(false)
const result = ref<Pick<DatabaseDto, 'first_published_at' | 'record_url'>>()
const published = computed(() => props.database.record_url ? props.database : result.value)
const doi = computed(() => props.database.identifiers?.find(item => item.doi)?.doi)
const valid = computed(() => confirmed.value && fields.every(field => metadata[field].trim().length > 0))
const service = useDatabaseService()

async function publish () {
  if (busy.value || !valid.value) return
  busy.value = true
  failed.value = false
  try {
    result.value = await service.publish(props.database.id, metadata)
    emit('published')
  } catch {
    failed.value = true
  } finally {
    busy.value = false
  }
}
</script>
