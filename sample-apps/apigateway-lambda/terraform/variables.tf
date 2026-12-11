## Lambda function related configurations
variable "function_name" {
  type        = string
  description = "Name of sample app function"
  default     = "aws-opentelemetry-distro-java"
}

variable "architecture" {
  type        = string
  description = "Lambda function architecture, either arm64 or x86_64"
  default     = "x86_64"
}

variable "runtime" {
  type        = string
  description = "Java runtime version used for Lambda Function"
  default     = "java17"
}

variable "lambda_tracing_mode" {
  type        = string
  description = "Lambda function tracing mode"
  default     = "Active"
}

variable "adot_layer_arn" {
  type        = string
  description = "ARN of the ADOT JAVA layer"
  default     = null
}

variable "lambda_role_arn" {
  type        = string
  description = "ARN of an existing IAM role to use as the Lambda execution role. If empty, a new role is created. A supplied role must trust lambda.amazonaws.com (sts:AssumeRole) and grant the same permissions as the created role: AWSLambdaBasicExecutionRole, AWSXRayDaemonWriteAccess and S3ListBucketsPolicy (s3:ListAllMyBuckets on *)."
  default     = ""
}

## API Gateway related configurations
variable "api_gateway_name" {
  type        = string
  description = "Name of API gateway to create"
  default     = "aws-opentelemetry-distro-java"
}

variable "apigw_tracing_enabled" {
  type        = string
  description = "API Gateway REST API tracing enabled or not"
  default     = "true"
}