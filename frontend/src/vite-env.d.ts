/// <reference types="vite/client" />

declare module 'foliate-js/view.js' {
  export function makeBook(file: unknown): Promise<unknown>;
}

declare module 'foliate-js/epub.js' {
  export class EPUB {
    constructor(loader: {
      loadText: (name: string) => Promise<string | null>;
      loadBlob: (name: string, type?: string) => Promise<Blob | null>;
      getSize: (name: string) => number;
    });
    init(): Promise<unknown>;
  }
}

declare module '*.wasm?url' {
  const src: string;
  export default src;
}
