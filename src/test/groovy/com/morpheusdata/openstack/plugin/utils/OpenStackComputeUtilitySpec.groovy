package com.morpheusdata.openstack.plugin.utils

import spock.lang.Specification

class OpenStackComputeUtilitySpec extends Specification {

	void "getToken does not install JVM-wide SSL trust overrides"() {
		given: "the compiled class' declared fields and source"
		def declaredFieldNames = OpenStackComputeUtility.declaredFields*.name
		def sourceFile = new File('src/main/groovy/com/morpheusdata/openstack/plugin/utils/OpenStackComputeUtility.groovy')

		expect: "the dead static ignoreSsl field is gone"
		!declaredFieldNames.contains('ignoreSsl')

		and: "no reference to the JVM-wide SSLUtility trust-all helpers remains in the class source"
		!sourceFile.text.contains('SSLUtility')

		and: "callApi still scopes SSL trust-all to a single request via HttpApiClient.RequestOptions"
		sourceFile.text.contains('new HttpApiClient.RequestOptions(') && sourceFile.text.contains('ignoreSSL: true')
	}
}
