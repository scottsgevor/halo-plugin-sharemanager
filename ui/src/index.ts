import './styles/tailwind.css'

import { definePlugin } from '@halo-dev/ui-shared'
import { IconLink } from '@halo-dev/components'
import { markRaw } from 'vue'

export default definePlugin({
  components: {},
  routes: [
    {
      parentName: 'Root',
      route: {
        path: '/sharelinks',
        name: 'ShareLinks',
        component: () => import('./views/ShareLinkList.vue'),
        meta: {
          title: '文件分享管理',
          searchable: true,
          permissions: ['plugin:sharemanager:share:view', 'plugin:sharemanager:share:manage'],
          menu: {
            name: '文件分享管理',
            group: 'content',
            icon: markRaw(IconLink),
            priority: 0,
          },
        },
      },
    },
  ],
  extensionPoints: {},
})
