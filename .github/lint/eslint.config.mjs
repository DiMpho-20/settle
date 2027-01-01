// Mistakes and format of the pages' JavaScript. CI installs ESLint for this alone; the pages themselves use no packages.
//   npx --yes eslint@10.17.0 --config .github/lint/eslint.config.mjs settle-core/src/main/resources/static load
const browser = ['addEventListener', 'AbortController', 'AbortSignal', 'clearTimeout', 'console', 'crypto', 'CSS', 'document', 'Event', 'fetch',
  'FormData', 'history', 'IntersectionObserver', 'KeyboardEvent', 'location', 'matchMedia', 'performance', 'removeEventListener', 'requestAnimationFrame',
  'cancelAnimationFrame', 'ResizeObserver', 'scrollTo', 'sessionStorage', 'setInterval', 'clearInterval', 'setTimeout', 'URL', 'URLSearchParams', 'window',
  'devicePixelRatio', 'getSelection', 'Option', 'scrollY', 'getComputedStyle', 'innerHeight', 'innerWidth', 'navigator', 'Node', 'Path2D', 'structuredClone'];

export default [{
  files: ['**/*.js'],
  languageOptions: { ecmaVersion: 2024, sourceType: 'module', globals: Object.fromEntries([...browser, '__ENV' /* k6, for load/ */].map(name => [name, 'readonly'])) },
  linterOptions: { reportUnusedDisableDirectives: 'error' },
  rules: {
    'constructor-super': 'error', 'for-direction': 'error', 'getter-return': 'error', 'no-async-promise-executor': 'error',
    'no-compare-neg-zero': 'error', 'no-cond-assign': 'error', 'no-const-assign': 'error', 'no-constant-condition': 'error',
    'no-control-regex': 'error', 'no-debugger': 'error', 'no-dupe-args': 'error', 'no-dupe-else-if': 'error', 'no-dupe-keys': 'error',
    'no-duplicate-case': 'error', 'no-duplicate-imports': 'error', 'no-empty': 'error', 'no-fallthrough': 'error', 'no-func-assign': 'error',
    'no-import-assign': 'error', 'no-irregular-whitespace': 'error', 'no-loss-of-precision': 'error', 'no-redeclare': 'error',
    'no-self-assign': 'error', 'no-self-compare': 'error', 'no-template-curly-in-string': 'error', 'no-undef': 'error',
    'no-unreachable': 'error', 'no-unsafe-finally': 'error', 'no-unsafe-optional-chaining': 'error', 'no-unused-vars': ['error', { caughtErrors: 'none' }],
    'no-use-before-define': ['error', { functions: false, variables: false }], 'use-isnan': 'error', 'valid-typeof': 'error',
    // Texts from the API are shown as text. Anything that could run them as markup or code is not used at all.
    'no-eval': 'error', 'no-implied-eval': 'error', 'no-new-func': 'error', 'no-script-url': 'error',
    'no-restricted-properties': ['error', ...['innerHTML', 'outerHTML', 'insertAdjacentHTML', 'write'].map(property => ({ property, message: 'Use textContent.' }))],
    eqeqeq: ['error', 'always', { null: 'ignore' }], 'no-var': 'error', 'prefer-const': ['error', { ignoreReadBeforeAssign: true }],
    'max-len': ['error', { code: 200, ignoreStrings: true, ignoreTemplateLiterals: true, ignoreRegExpLiterals: true }],
    semi: ['error', 'always'], quotes: ['error', 'single', { avoidEscape: true, allowTemplateLiterals: true }], 'no-tabs': 'error',
    'no-trailing-spaces': 'error', 'eol-last': 'error', indent: 'off',
  },
}];
