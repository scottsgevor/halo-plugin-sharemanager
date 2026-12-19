import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

describe('share link list filter and sort guards', () => {
  const listPath = fileURLToPath(
    new URL('../views/ShareLinkList.vue', import.meta.url),
  )
  const list = readFileSync(listPath, 'utf8')
  const template = list.slice(list.indexOf('<template>'))
  const styleBlock = list.slice(list.indexOf('<style scoped>'))

  it('uses Halo console filter components and string password values', () => {
    expect(list).toContain("from 'vue-router'")
    expect(template).toContain('<SearchInput')
    expect(template).toContain('<FilterCleanButton')
    expect(template).toContain('<FilterDropdown')
    for (const label of ['启停', '有效期', '提取码', '排序']) {
      expect(template).toContain(`label="${label}"`)
    }
    expect(template).not.toContain('label="状态"')
    expect(list).toContain("value: 'true'")
    expect(list).toContain("value: 'false'")
    expect(list).toContain('启用中')
    expect(list).toContain('已停用')
    expect(list).toContain('未过期')
    expect(list).toContain('已过期')
    expect(list).toContain('有提取码')
    expect(list).toContain('无提取码')
    expect(list).toContain('到期时间：近→远（永久有效排最后）')
    expect(list).toContain('到期时间：远→近（永久有效排最前）')
  })

  it('uses scoped wrapping layout instead of layered hidden utilities', () => {
    expect(styleBlock).toContain('.share-list-toolbar')
    expect(styleBlock).toContain('.share-list-toolbar-row')
    expect(styleBlock).toContain('.share-list-filters')
    expect(styleBlock).toContain('flex-wrap: wrap')
    expect(styleBlock).toContain('white-space: nowrap')
    expect(styleBlock).toContain('flex: 1 1 12rem')
    expect(styleBlock).toContain('max-width: 16rem')
    expect(styleBlock).toContain('flex: 1 1 16rem')
    expect(template).toContain('class="share-list-total"')
    expect(template).not.toContain('hidden sm:block')
    expect(styleBlock).toContain('width: 224px')
    expect(styleBlock).toContain('width: 344px')
    expect(styleBlock).toContain('width: 508px')
    expect(styleBlock).toContain('width: 808px')
  })

  it('distinguishes empty system from filtered empty state', () => {
    expect(template).toContain('<template v-if="appliedHasFilter">')
    expect(template).not.toContain('<template v-if="hasFilter">')
    expect(template).toContain('v-if="hasActiveConditions"')
    expect(list).toContain('const appliedHasFilter = ref(false)')
    expect(list).toContain('appliedHasFilter.value = requestHasFilter')
    expect(list).toContain('params.enabled !== undefined')
    expect(list).toContain('params.expired !== undefined')
    expect(list).toContain('totalAll.value = result.totalAll ?? total.value')
    expect(template).toContain("totalAll === 0 ? '暂无分享' : '未找到匹配的分享'")
    expect(template).toContain('重置筛选')
    expect(template).toContain('<template #actions>')
    expect(list).toContain('function resetFilters()')
  })

  it('clears keyword debounce timers on reset, filter changes, and route updates', () => {
    expect(list).toContain('function cancelKeywordTimer()')
    expect(list).toContain('clearTimeout(searchTimer)')
    expect(list).toContain('SEARCH_DEBOUNCE_MS')
    expect(list).toMatch(/function resetFilters\(\)[\s\S]*cancelKeywordTimer\(\)/)
    expect(list).toMatch(/function resetPageAndReload\(\)[\s\S]*cancelKeywordTimer\(\)/)
    expect(list).toMatch(/function applyRouteQuery\([\s\S]*cancelKeywordTimer\(\)/)
    expect(list).toMatch(/function onPageChange\(\)[\s\S]*cancelKeywordTimer\(\)/)
  })

  it('drops stale list responses and syncs URL query bidirectionally', () => {
    expect(list).toContain('let requestSeq = 0')
    expect(list).toContain('const seq = ++requestSeq')
    expect(list).toContain('if (seq !== requestSeq)')
    expect(list).toContain('watch(')
    expect(list).toContain('() => route.query')
    expect(list).toContain('function syncRouteQuery()')
    expect(list).toContain('router.replace(')
    expect(list).toContain('sameShareListState')
    expect(list).toContain('serializeQuery')
  })
})
