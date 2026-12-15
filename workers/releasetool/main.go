// releasetool prepares release metadata. It is a build-time tool, not part of the application.
//
//	releasetool components --dir MODULES --os OS --arch ARCH --out DIR [--java true]
//	releasetool modules-json --fragments DIR --base-url URL [--previous FILE] --out FILE [--assets-out FILE]
//	releasetool app-json --dir DIR --version X --base-url URL --notes FILE --out FILE
//	releasetool notes --changelog FILE --version X --out FILE
//	releasetool checksums --dir DIR --out FILE
//
// The JSON it writes follows UPDATE_SPECIFICATION.md (schema 2) and is accepted by the updater; a test runs the real
// updater against it. Nothing here signs anything: files carry a size and SHA-256 only.
package main

import (
	"fmt"
	"os"
	"strings"
)

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	flags := parseFlags(os.Args[2:])
	var err error
	switch os.Args[1] {
	case "components":
		err = cmdComponents(flags)
	case "modules-json":
		err = cmdModulesJSON(flags)
	case "app-json":
		err = cmdAppJSON(flags)
	case "notes":
		err = cmdNotes(flags)
	case "checksums":
		err = cmdChecksums(flags)
	default:
		usage()
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "releasetool:", err)
		os.Exit(1)
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: releasetool components|modules-json|app-json|notes|checksums --flag value ...")
	os.Exit(2)
}

func parseFlags(args []string) map[string]string {
	m := map[string]string{}
	for i := 0; i+1 < len(args); i += 2 {
		if !strings.HasPrefix(args[i], "--") {
			fmt.Fprintln(os.Stderr, "releasetool: unexpected argument", args[i])
			os.Exit(2)
		}
		m[strings.TrimPrefix(args[i], "--")] = args[i+1]
	}
	return m
}

func need(f map[string]string, names ...string) error {
	for _, n := range names {
		if f[n] == "" {
			return fmt.Errorf("missing --%s", n)
		}
	}
	return nil
}
