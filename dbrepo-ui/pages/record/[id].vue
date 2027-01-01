<template>
  <v-container>
    <v-progress-linear v-if="pending" indeterminate />
    <v-alert v-else-if="!record" type="warning">{{ $t('publication.missing') }}</v-alert>
    <article v-else>
      <p class="text-overline">{{ $t('publication.evolving') }}</p>
      <h1 class="text-h4 mb-3">{{ record.titles[0]?.title }}</h1>
      <p>{{ record.creators.map(creator => creator.creator_name).join(', ') }}</p>
      <p>{{ record.publisher }} · {{ record.publication_year }}</p>
      <p class="my-4"><a :href="record.record_url">{{ record.record_url }}</a></p>
      <v-alert type="info" variant="tonal">{{ $t('publication.scope') }}</v-alert>
      <p class="my-4">{{ $t('publication.access') }}</p>
      <v-btn color="primary" :to="'/database/' + record.database_id + '/info'">
        {{ $t('publication.open') }}
      </v-btn>
    </article>
  </v-container>
</template>

<script setup lang="ts">
const route = useRoute()
const config = useRuntimeConfig()
const id = String(route.params.id)
if (!/^[0-9a-f-]{36}$/i.test(id)) throw createError({ statusCode: 404 })
const { data: record, pending } = await useFetch<IdentifierDto>(`${config.public.api.client}/api/v1/identifier/${id}`, {
  headers: { Accept: 'application/json' },
  transform: data => {
    if (!data.record_url || data.type !== 'database') throw createError({ statusCode: 404 })
    return data
  }
})
useHead(() => ({
  title: record.value?.titles[0]?.title,
  link: record.value ? [{ rel: 'canonical', href: record.value.record_url }] : []
}))
</script>
