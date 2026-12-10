package at.ac.tuwien.ifs.dbrepo.core.api.container;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.*;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = DistinctContainerUsers.Validator.class)
public @interface DistinctContainerUsers {
    String message() default "must differ from privileged_username";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};

    class Validator implements ConstraintValidator<DistinctContainerUsers, CreateContainerDto> {
        public boolean isValid(CreateContainerDto data, ConstraintValidatorContext context) {
            if (data == null || data.getReadonlyUsername() == null ||
                    !data.getReadonlyUsername().equals(data.getPrivilegedUsername())) return true;
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate(context.getDefaultConstraintMessageTemplate())
                    .addPropertyNode("readonlyUsername").addConstraintViolation();
            return false;
        }
    }
}
