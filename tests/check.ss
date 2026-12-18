(import (chezscheme) (moi test) (prefix (moi json) json:) (prefix (moi-google-billing) provider/))

(test "moi-google-billing provider commands"
  (expect (provider/session 'store "sku" "key" #f))
  (expect (provider/session 'store "sku" "key" (provider/refresh 1)))
  (expect (provider/session 'store "sku" "key" (provider/purchase 2)))
  (expect (provider/session 'store "sku" "key" (provider/acknowledge 3 "token")))
  (expect-raises condition? (provider/acknowledge 3 ""))
  (expect-raises condition? (provider/session 'store "" "key" #f))
  (expect-raises condition? (provider/session 'store "sku" "key" 'buy))
  (expect-raises condition? (provider/purchase 0)))

(test "moi-google-billing direct SDKs and reviewed classpaths"
  ;; The app resolves the transitive graph. Check the manifest and any
  ;; supplied release locks without assuming particular indirect versions.
  (define spec (json:parse (call-with-input-file "moi-package.json" get-string-all)))
  (define android (json:ref (json:ref spec "native") "android"))
  (expect (not (json:ref android "constraints")))
  (for-each
    (lambda (path)
      (define lock (json:parse (call-with-input-file path get-string-all)))
      (expect (zero? (vector-length (json:ref lock "constraints"))))
      (for-each (lambda (cp)
                  (let ([graph (json:ref (json:ref lock cp) "graph")])
                    (vector-for-each (lambda (pin) (expect (json:ref graph pin)))
                                     (json:ref android "maven"))))
                '("releaseCompileClasspath" "releaseRuntimeClasspath")))
    (command-line-arguments)))
