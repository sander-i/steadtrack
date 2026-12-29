import { defineConfig, presetIcons, presetUno } from 'unocss'

// 主题色一律引用 styles/tokens.css 中的 CSS 变量，避免两套色值漂移。
export default defineConfig({
  presets: [
    presetUno(),
    presetIcons({
      scale: 1.1,
      warn: true,
      extraProperties: {
        display: 'inline-block',
        'vertical-align': 'middle',
      },
    }),
  ],
  theme: {
    colors: {
      brand: {
        DEFAULT: 'var(--brand-500)',
        50: 'var(--brand-50)',
        100: 'var(--brand-100)',
        200: 'var(--brand-200)',
        300: 'var(--brand-300)',
        400: 'var(--brand-400)',
        500: 'var(--brand-500)',
        600: 'var(--brand-600)',
        700: 'var(--brand-700)',
        800: 'var(--brand-800)',
        900: 'var(--brand-900)',
      },
      ink: {
        DEFAULT: 'var(--n-900)',
        900: 'var(--n-900)',
        800: 'var(--n-800)',
        700: 'var(--n-700)',
        600: 'var(--n-600)',
        500: 'var(--n-500)',
        400: 'var(--n-400)',
        300: 'var(--n-300)',
        200: 'var(--n-200)',
        100: 'var(--n-100)',
        50: 'var(--n-50)',
      },
      surface: 'var(--n-0)',
      canvas: 'var(--n-50)',
      success: 'var(--success)',
      warning: 'var(--warning)',
      danger: 'var(--danger)',
      info: 'var(--info)',
    },
    fontFamily: {
      sans: 'var(--font-sans)',
      mono: 'var(--font-mono)',
    },
    borderRadius: {
      xs: 'var(--r-xs)',
      sm: 'var(--r-sm)',
      md: 'var(--r-md)',
      lg: 'var(--r-lg)',
      xl: 'var(--r-xl)',
    },
  },
  shortcuts: {
    'flex-center': 'flex items-center justify-center',
    'shell-icon': 'inline-block shrink-0',
  },
})
