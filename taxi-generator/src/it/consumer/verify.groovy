def generated = new File(basedir, 'target/generated-sources/taxi/example/bindings/customer/crm/Customer.java')
def compiled = new File(basedir, 'target/classes/example/Consumer.class')
def wrapper = new File(basedir, 'target/generated-sources/taxi/example/bindings/customer/crm/CustomerId.java')
def action = new File(basedir, 'target/generated-sources/taxi/example/bindings/customer/crm/CustomerActions.java')
def union = new File(basedir, 'target/generated-sources/taxi/example/bindings/customer/crm/CustomerEvent.java')
def registry = new File(basedir, 'target/generated-sources/taxi/example/bindings/GeneratedSemanticRegistry.java')
assert generated.isFile()
assert compiled.isFile()
assert registry.isFile()
assert action.text.contains('customer.crm.CustomerActions.change')
assert union.text.contains('sealed interface CustomerEvent permits')
assert !new File(basedir, 'target/generated-sources/taxi/example/bindings/customer/crm/DocumentationOnly.java').exists()
assert !generated.text.contains('io.github.gmcnicol.kernel.internal')
assert wrapper.text.contains('@JsonValue')
assert wrapper.text.contains('JsonCreator.Mode.DELEGATING')
assert new File(basedir, 'build.log').text.contains('linter rule no-primitive-types-on-models')
def imported = new File(basedir,
        'target/classes/META-INF/saas-kernel/imports/179b47ce873f35fe0bc948e05cc8fa40923fa48bc85c99193567e29957293f66.taxi')
assert imported.isFile()
assert new File(basedir, 'target/classes/META-INF/saas-kernel/publication/manifest.properties').isFile()

def hashes = {
    def digest = java.security.MessageDigest.getInstance('SHA-256')
    def root = new File(basedir, 'target/generated-sources/taxi')
    def files = []
    root.eachFileRecurse(groovy.io.FileType.FILES) { files << it }
    files.sort { it.path }.each { file ->
        digest.update(root.toPath().relativize(file.toPath()).toString().bytes)
        digest.update(file.bytes)
    }
    digest.digest()
}
def first = hashes()
def maven = new File(System.getProperty('maven.home'), 'bin/mvn').absolutePath
def command = [maven, '-q', "-Dmaven.repo.local=${localRepositoryPath}", 'clean', 'generate-sources'].collect { it.toString() }
assert new ProcessBuilder(command).directory(basedir).inheritIO().start().waitFor() == 0
assert java.util.Arrays.equals(first, hashes())

def taxi = new File(basedir, 'src/main/taxi/customer.taxi')
taxi.text = taxi.text.replace('\nmodel Removable {}\n', '\n')
assert new ProcessBuilder(command.dropRight(2) + ['generate-sources']).directory(basedir).inheritIO().start().waitFor() == 0
assert !new File(basedir, 'target/generated-sources/taxi/example/bindings/customer/crm/Removable.java').exists()

// Capabilities are principal-specific authority, never Candidate Payloads or workflow Facts.
def originalTaxi = taxi.text
taxi.text = taxi.text.replace('model ChangeCustomer', '@Capability\nmodel ChangeCustomer')
assert new ProcessBuilder(command.dropRight(2) + ['generate-sources']).directory(basedir).inheritIO().start().waitFor() != 0
taxi.text = originalTaxi
assert new ProcessBuilder(command.dropRight(2) + ['compile']).directory(basedir).inheritIO().start().waitFor() == 0

// Expected javac diagnostics must not become GitHub failure annotations on a passing build.
def expectCompileFailure = { File source ->
    def process = new ProcessBuilder(command.dropRight(2) + ['compile']).directory(basedir)
            .redirectErrorStream(true).start()
    def output = process.inputStream.getText('UTF-8')
    assert process.waitFor() != 0 && output.contains(source.name + ':[') : output
    println "Confirmed expected compiler rejection: ${source.name}"
}

// A descriptor cannot carry another generated binding's value in a clean consumer.
def wrong = new File(basedir, 'src/main/java/example/WrongCapability.java')
wrong.text = '''package example;
import example.bindings.customer.crm.*;
import io.github.gmcnicol.kernel.application.TypedCapability;
class WrongCapability {
    TypedCapability<ManageCustomer> wrong = new TypedCapability<>(ManageCustomer.TYPE, new ChangeCustomer("wrong"));
}
'''
expectCompileFailure(wrong)
wrong.delete()

def wrongRead = new File(basedir, 'src/main/java/example/WrongRead.java')
wrongRead.text = '''package example;
import example.bindings.customer.crm.*;
import io.github.gmcnicol.kernel.application.*;
class WrongRead {
    void consume(AuthorisedRecord<CustomerRead> view, CustomerRead raw) {
        ReadValue<String> foreign = view.get(Customer.READ_NAME);
        AuthorisedRecord<CustomerRead> notAuthorised = raw;
        ReadPage<Customer> foreignPage = new ReadPage<CustomerRead>(java.util.List.of(view), java.util.OptionalLong.empty(), java.util.Optional.empty());
        java.util.Set<ReadPath<CustomerRead, ?>> foreignQuery = java.util.Set.of(Customer.READ_NAME);
    }
}
'''
expectCompileFailure(wrongRead)
wrongRead.delete()

// Each final-disclosure misuse must fail independently, without relying on another error.
[
    'AuthorisedDisclosures.Formatter<CustomerRead> formatter = (views, output) -> { CustomerRead raw = views.getFirst(); };',
    'void misuse(CustomerRead raw) { AuthorisedDisclosures.Prepared<CustomerRead> handle = raw; }',
    'AuthorisedDisclosures.Sink sink = (byte[] bytes) -> {};'
].each { misuse ->
    def wrongDisclosure = new File(basedir, 'src/main/java/example/WrongDisclosure.java')
    wrongDisclosure.text = '''package example;
import example.bindings.customer.crm.*;
import io.github.gmcnicol.kernel.application.*;
class WrongDisclosure { ''' + misuse + ' }'
    expectCompileFailure(wrongDisclosure)
    wrongDisclosure.delete()
}

// Parent DTOs and collections deliberately have no generated disclosure path.
def unsafeRead = new File(basedir, 'src/main/java/example/UnsafeRead.java')
unsafeRead.text = '''package example;
import example.bindings.customer.crm.*;
class UnsafeRead { Object parent = CustomerRead.READ_DETAILS; Object list = CustomerRead.READ_CHILDREN; }
'''
expectCompileFailure(unsafeRead)
unsafeRead.delete()
assert new ProcessBuilder(command.dropRight(2) + ['clean', 'compile']).directory(basedir).inheritIO().start().waitFor() == 0
