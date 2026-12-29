// SPDX-License-Identifier: MIT
/// <reference types="vite/client" />

/** 由 vite.config.ts 的 define 注入 */
declare const __APP_NAME__: string
declare const __APP_VERSION__: string
declare const __BUILD_TIME__: string

interface ImportMetaEnv {
  /** 无 window 环境下的站点公开基址回退值。 */
  readonly VITE_PUBLIC_BASE_URL?: string
  /** 外链 URL 非法时用于展示的 Docmost 基址。 */
  readonly VITE_DOCMOST_BASE_URL?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
