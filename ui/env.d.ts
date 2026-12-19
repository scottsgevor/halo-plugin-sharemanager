/// <reference types="vite/client" />

// 以下全局组件由 Halo Console 应用在运行时注册；@halo-dev/components 与
// @halo-dev/ui-shared 2.27.0 的发布产物均未导出它们的类型定义（已核对 npm
// 包的 .d.ts），无法在不复制 Console 源码类型的前提下声明精确 props/事件，
// 因此保留 any 兜底，仅在此说明原因。
declare module 'vue' {
  export interface GlobalComponents {
    AttachmentSelectorModal: any
    FilterCleanButton: any
    FilterDropdown: any
    SearchInput: any
    FormKit: any
  }
}

export {}
