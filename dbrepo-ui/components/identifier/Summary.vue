<template>
  <v-card
    :title="$t('pages.identifier.title')"
    variant="flat"
    rounded="0">
    <v-card-text>
      <v-alert v-if="identifier?.type === 'subset'" type="info" variant="tonal">
        {{ $t('publication.sort') }}
      </v-alert>
      <v-alert
        v-if="identifier?.data_unavailable_at"
        type="info"
        variant="tonal"
        :title="$t('pages.identifier.unavailable.title')">
        {{ $t('pages.identifier.unavailable.detail', { date: formatTimestampUTCLabel(identifier.data_unavailable_at) }) }}
        <div class="mt-2">
          <IdentifierDownloadButton
            :pid="identifier.id"
            content-type="application/json"
            filename="citation.json"
            variant="outlined">
            {{ $t('pages.identifier.unavailable.metadata') }}
          </IdentifierDownloadButton>
        </div>
      </v-alert>
      <v-list
        v-if="identifier"
        lines="two"
        dense>
        <v-list-item
          :title="$t('pages.identifier.id.title')"
          density="compact">
          {{ identifier.id }}
        </v-list-item>
        <v-list-item
          :title="$t('pages.identifier.pid.title')"
          density="compact">
          <Banner v-if="!loading" :identifier="identifier" />
        </v-list-item>
        <v-list-item
          :title="$t('pages.identifier.titles.title')"
          density="compact">
          <p
            v-for="(title, i) in identifier.titles"
            :key="`t-${i}`">
            <v-badge
              v-if="language(title?.title)"
              inline
              color="secondary"
              :content="language(title?.title)">
                <span
                  class="text-subtitle-2">
                  {{ title?.title }}
                </span>
            </v-badge>
            <span
              v-else>
              {{ title?.title }}
            </span>
          </p>
        </v-list-item>
        <v-list-item
          :title="$t('pages.identifier.descriptions.title')"
          density="compact">
          <div
            v-for="(description, i) in identifier.descriptions"
            :key="`d-${i}`">
            <div
              v-if="description?.type && description?.language">
              <v-badge
                v-if="language(description?.language)"
                inline
                color="secondary"
                :content="language(description?.language)">
                <span
                  class="text-subtitle-2">
                  {{ description?.type }}
                </span>
              </v-badge>
            </div>
            <span
              v-else
              class="text-subtitle-2">
              {{ description?.type }}
            </span>
            <p>
              {{ description?.description }}
            </p>
          </div>
        </v-list-item>
        <v-list-item
          :title="$t('pages.identifier.publisher.title')"
          density="compact">
          <div>
            {{ identifier.publisher }}
          </div>
        </v-list-item>
        <v-list-item
          :title="$t('pages.identifier.creators.title')"
          density="compact">
          <Creators
            :person-or-orgs="identifier.creators" />
        </v-list-item>
        <v-list-item
          v-if="identifierLang"
          :title="$t('pages.identifier.language.title')"
          density="compact">
          <div>
            {{ identifierLang }}
          </div>
        </v-list-item>
        <v-list-item
          v-if="publication"
          :title="$t('pages.identifier.publication-date.title')"
          density="compact">
          <div>
            {{ publication }}
          </div>
        </v-list-item>
        <v-list-item
          v-if="identifier.related_identifiers"
          :title="$t('pages.identifier.related-identifiers.title')"
          density="compact">
          <p
            v-for="(related, i) in identifier.related_identifiers"
            :key="`r-${i}`">
            <Banner
              :identifier="related" />
          </p>
        </v-list-item>
        <v-list-item
          v-if="identifier.funders && identifier.funders.length > 0"
          :title="$t('pages.identifier.funders.title')"
          density="compact">
          <p
            v-for="(funder, i) in identifier.funders"
            :key="`f-${i}`">
            <a
              v-if="funder.funder_identifier"
              :href="funder.funder_identifier">
              {{ funder.funder_name }}
            </a>
            <span
              v-if="funder.award_title"
              class="ml-1">
              {{ funder.award_title }}
            </span>
            <span
              v-if="funder.award_number"
              class="ml-1">
              ({{ funder.award_number }})
            </span>
          </p>
        </v-list-item>
        <v-list-item
          v-if="hasLicenses"
          :title="$t('pages.identifier.licenses.title')"
          density="compact">
          <p
            v-for="(license, i) in identifier.licenses"
            :key="`l-${i}`">
            <span>
              <span>
                {{ i > 0 ? ', ' : '' }}
              </span>
              <a
                v-if="license"
                :href="license.uri">
                {{ license.identifier }}
              </a>
            </span>
          </p>
        </v-list-item>
        <v-list-item
          v-if="canCitation"
          :title="$t('pages.identifier.citation.title')"
          density="compact">
          <Citation
            :identifier="identifier" />
        </v-list-item>
      </v-list>
    </v-card-text>
  </v-card>
</template>

<script>
import Citation from '@/components/identifier/Citation.vue'
import IsniIcon from '@/components/icons/IsniIcon.vue'
import OrcidIcon from '@/components/icons/OrcidIcon.vue'
import RorIcon from '@/components/icons/RorIcon.vue'
import Banner from '@/components/identifier/Banner.vue'
import Persist from '@/components/identifier/Persist.vue'
import Creators from '@/components/identifier/Creators.vue'
import {formatLanguage, formatTimestampUTCLabel, languages} from '@/utils'
import { useCacheStore } from '@/stores/cache.js'

export default {
  components: {
    Persist,
    Citation,
    IsniIcon,
    OrcidIcon,
    RorIcon,
    Banner,
    Creators
  },
  props: {
    identifier: {
      type: Object,
      default () {
        return null
      }
    }
  },
  data () {
    return {
      loading: false,
      cacheStore: useCacheStore()
    }
  },
  computed: {
    access () {
      return this.cacheStore.getAccess
    },
    database () {
      return this.cacheStore.getDatabase
    },
    pid () {
      return `/pid/${this.database.identifier.id}`
    },
    identifierLang () {
      if (!this.identifier) {
        return null
      }
      return this.identifier.language ? formatLanguage(this.identifier.language.toLowerCase()) : null
    },
    hasLicenses () {
      if (!this.identifier) {
        return null
      }
      return this.identifier.licenses && this.identifier.licenses.length > 0
    },
    publication () {
      if (!this.identifier) {
        return null
      }
      if (this.identifier.publication_year && !this.identifier.publication_month && !this.identifier.publication_day) {
        return this.identifier.publication_year
      } else if (this.identifier.publication_year && this.identifier.publication_month && this.identifier.publication_day) {
        const month = this.identifier.publication_month
        const day = this.identifier.publication_day
        return `${this.identifier.publication_year}-${month < 9 ? '0' + month : month}-${day < 9 ? '0' + day : day}`
      } else {
        return null
      }
    },
    canCitation () {
      if (!this.identifier) {
        return null
      }
      return this.identifier.status === 'published'
    }
  },
  methods: {
    formatTimestampUTCLabel,
    languages,
    language(code) {
      const filter = languages().filter(lang => lang.code === code)
      if (filter.length === 0) {
        return null
      }
      return filter[0].name
    }
  }
}
</script>
