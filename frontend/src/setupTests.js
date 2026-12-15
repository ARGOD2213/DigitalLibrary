// Runs before every test file (react-scripts picks this file up automatically).
// react-router 7 uses TextEncoder/TextDecoder, which the jsdom version bundled with
// react-scripts 5 does not provide, so we borrow Node's built-in ones.
import { TextEncoder, TextDecoder } from 'util';

if (typeof globalThis.TextEncoder === 'undefined') {
  globalThis.TextEncoder = TextEncoder;
}
if (typeof globalThis.TextDecoder === 'undefined') {
  globalThis.TextDecoder = TextDecoder;
}
