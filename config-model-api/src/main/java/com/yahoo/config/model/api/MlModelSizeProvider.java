// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.config.model.api;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;

import java.net.URI;
import java.util.OptionalLong;

/**
 * Provides the sizes of the machine learning model files of an application: files in the application package and files at URLs.
 *
 * A config server builds the config model again from ZooKeeper when it activates the application.
 * ZooKeeper does not hold the model files of the application package, and the config model does not download files at URLs.
 * So an implementation which needs the same sizes in every build may store them in
 * {@link ApplicationPackage#MODELS_GENERATED_REPLICATED_DIR}, which the config server writes to ZooKeeper.
 *
 * The implementation can be injected into the config server as a component.
 * At most one implementation may be registered.
 *
 * @author glebashnik
 */
public interface MlModelSizeProvider {

    /** Returns the size in bytes of the given model file in the given application package, or empty if the size is unknown. */
    OptionalLong sizeInBytes(ApplicationPackage applicationPackage, ApplicationFile file);

    /** Returns the size in bytes of the model file at the given URL, or empty if the size is unknown. */
    OptionalLong sizeInBytes(ApplicationPackage applicationPackage, URI uri);

    /** Returns a provider that knows no sizes. */
    static MlModelSizeProvider none() {
        return new MlModelSizeProvider() {
            @Override
            public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, ApplicationFile file) { return OptionalLong.empty(); }

            @Override
            public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, URI uri) { return OptionalLong.empty(); }
        };
    }

}
