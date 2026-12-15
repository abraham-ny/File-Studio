module example.com/hello-module

go 1.24

require github.com/abraham-ny/File-Studio/workers v0.0.0

// The SDK is part of the FileStudio source tree. Point this at your copy of it.
replace github.com/abraham-ny/File-Studio/workers => ../../workers
