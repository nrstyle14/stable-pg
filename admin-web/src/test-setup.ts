import { cleanup } from '@testing-library/react'
import { afterEach } from 'vitest'

// jsdom에는 dialog의 showModal이 없다.
HTMLDialogElement.prototype.showModal = function () { this.open = true }

afterEach(() => { cleanup(); sessionStorage.clear() })
