# Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
vespa_define_module(
    DEPENDS
    vespalog
    vespa_storage
    vespa_config
    vespalib
    vespa_document
    vespa_vdslib
    vespa_searchlib
    vespa_searchsummary

    LIBS
    src/vespa/searchvisitor
    src/vespa/vsm/common
    src/vespa/vsm/config
    src/vespa/vsm/searcher
    src/vespa/vsm/vsm

    TESTS
    src/tests/charbuffer
    src/tests/docsum
    src/tests/document
    src/tests/fieldsearchspec
    src/tests/hitcollector
    src/tests/matching_elements_filler
    src/tests/nearest_neighbor_field_searcher
    src/tests/query_term_filter_factory
    src/tests/querywrapper
    src/tests/searcher
    src/tests/searchvisitor
    src/tests/sparse_tensor_dot_product_field_searcher
    src/tests/sparse_tensor_wand_field_searcher
    src/tests/textutil
    src/tests/tokens_converter
)
