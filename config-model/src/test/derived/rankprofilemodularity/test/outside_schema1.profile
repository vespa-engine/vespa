rank-profile outside_schema1 inherits in_schema1 {

    function fo1() {
        now
    }

    rank-profile child inherits outside_schema1 {

        function fo2() {
            5
        }
    }

}