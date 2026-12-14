export CGO_ENABLED := 1
export CGO_CFLAGS := $(filter-out -mthumb,$(CFLAGS)) --sysroot=$(SYSROOT) -target $(TARGET)
export CGO_LDFLAGS := $(LDFLAGS) --sysroot=$(SYSROOT) -target $(TARGET)
export GOOS := android
ifeq ($(ANDROID_ARCH_NAME),x86)
export GOARCH := 386
else ifeq ($(ANDROID_ARCH_NAME),x86_64)
export GOARCH := amd64
else
export GOARCH := $(ANDROID_ARCH_NAME)
endif

default: $(DESTDIR)/libwg-go.so

$(DESTDIR)/libwg-go.so:
	mkdir -p "$(DESTDIR)"
	go build -tags load_wgnt_wksp_by_name -trimpath -buildvcs=false -o "$(DESTDIR)/libwg-go.so" -buildmode c-shared
