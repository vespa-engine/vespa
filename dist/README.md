<!-- Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root. -->

# Building Vespa RPM

To manually build a Vespa RPM on AlmaLinux 9:

1. Add repo: ```dnf -y config-manager --add-repo=vespa-engine.repo```
2. Inspect vespa.spec.tmpl and install all RPM's marked with BuildRequires.
1. In the root of the Vespa source tree, execute : ```./dist.sh <Vespa version>```
1. Build the RPM with : ```rpmbuild -bb ~/rpmbuild/SPECS/vespa.spec```

The RPM should now be available in ~/rpmbuild/RPMS.

